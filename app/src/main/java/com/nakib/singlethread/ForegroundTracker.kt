package com.nakib.singlethread

/**
 * Pure foreground state machine fed with UsageStats events, kept
 * Android-free so the exact transitions can be host-tested
 * (tools/PacketEngineTest.kt).
 *
 * Why this exists (1.1.7 field bug): the old logic only looked at
 * the latest ACTIVITY_RESUMED in each poll window and, for the
 * launcher, required TWO distinct launcher events before clearing
 * the foreground app. Pressing Home produces exactly one launcher
 * resumed event, so the second never came: WhatsApp stayed
 * "online" on the home screen indefinitely, and the recents
 * component (Quickstep on ColorOS, not the resolved home package)
 * was treated as a regular foreground app and shown online.
 *
 * Rules now:
 *  - Events are applied in timestamp order; the poll overlap
 *    window replays recent events, so each event is deduplicated.
 *  - An app resumed makes it foreground immediately.
 *  - Home / launcher / recents (Quickstep) resumed NEVER becomes
 *    foreground; it starts a short grace timer, after which
 *    nobody is foreground (whitelist only). The grace covers
 *    passing through the launcher/recents while switching apps:
 *    the target app's resumed event cancels it.
 *  - Transient surfaces (permission dialogs, system UI shade)
 *    resumed change nothing.
 *  - Screen off / keyguard clears foreground immediately.
 */
class ForegroundTracker(private val homeGraceMs: Long = HOME_GRACE_MS) {

    enum class Surface { APP, HOME, TRANSIENT, SCREEN_OFF }

    var foreground: String? = null
        private set

    /** True once any relevant event has been applied (seed state known). */
    var seenAny: Boolean = false
        private set

    private var homeSince: Long = 0L

    // Dedupe for the overlap window replaying the same events on
    // consecutive polls. Bounded; entries older than the seed
    // window are pruned in evaluate().
    private val seen = LinkedHashSet<String>()

    fun onEvent(surface: Surface, pkg: String?, timeMs: Long) {
        val key = "$timeMs|${surface.ordinal}|$pkg"
        if (!seen.add(key)) return
        seenAny = true
        when (surface) {
            Surface.APP -> {
                if (pkg != null) {
                    foreground = pkg
                    homeSince = 0L
                }
            }
            Surface.HOME -> {
                // Keep the earliest home timestamp: repeated home
                // events (app drawer, recents -> home) must not
                // push the clear deadline further out.
                if (foreground != null && homeSince == 0L) homeSince = timeMs
            }
            Surface.TRANSIENT -> Unit
            Surface.SCREEN_OFF -> {
                foreground = null
                homeSince = 0L
            }
        }
    }

    /** Apply time-based transitions; call once per poll. */
    fun evaluate(nowMs: Long) {
        if (homeSince != 0L && nowMs - homeSince >= homeGraceMs) {
            foreground = null
            homeSince = 0L
        }
        if (seen.size > MAX_SEEN) {
            val cutoff = nowMs - SEED_WINDOW_MS
            seen.removeAll { it.substringBefore('|').toLongOrNull()?.let { t -> t < cutoff } ?: true }
        }
    }

    /** Seed fallback when no events exist at all (restart in one app). */
    fun seed(pkg: String?) {
        if (!seenAny && pkg != null && !isHomeSurface(pkg)) foreground = pkg
    }

    /** Safe-state: detection unreliable, nobody keeps access. */
    fun clear() {
        foreground = null
        homeSince = 0L
    }

    companion object {
        // Long enough to pass through recents/launcher while
        // switching, short enough that home feels realtime
        // (0.5 s poll + grace = cleared within ~1.2 s of Home).
        const val HOME_GRACE_MS = 700L
        private const val MAX_SEEN = 512
        private const val SEED_WINDOW_MS = 300_000L

        // Launcher / recents packages across OEMs. The recents
        // component is often a different package from the home
        // activity, so resolving HOME alone misses it.
        val KNOWN_HOME_PACKAGES = setOf(
            "com.android.quickstep",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.oppo.launcher",
            "com.coloros.launcher",
            "com.realme.launcher",
            "com.oneplus.launcher",
            "com.bbk.launcher2",
            "com.miui.home",
            "com.sec.android.app.launcher",
            "com.huawei.android.launcher",
            "com.transsion.hilauncher",
            "com.motorola.launcher3"
        )

        /**
         * True for home / launcher / recents surfaces, which must
         * never be treated — or shown — as a regular app: not as
         * foreground, not in the notification, not in the
         * whitelist list. [label] is the app's display label when
         * known; the recents component on ColorOS is labelled
         * "Quickstep" under a package that gives nothing away.
         */
        fun isHomeSurface(pkg: String, label: String? = null): Boolean {
            if (pkg in KNOWN_HOME_PACKAGES) return true
            val lower = pkg.lowercase()
            if ("quickstep" in lower) return true
            if (lower.endsWith(".launcher") || ".launcher." in lower) return true
            return label != null && label.equals("Quickstep", ignoreCase = true)
        }
    }
}

/**
 * App-switch race window (1.1.20 field bug): an app opened from
 * the launcher/recents often fires its first network request
 * before the next 0.5 s poll notices its ACTIVITY_RESUMED event,
 * so the request hits the TUN, gets RST, and the app shows
 * "not connected" even though it is foreground a moment later.
 *
 * Fix without touching steady-state behaviour or battery: for a
 * short window around a switch (home/recents event, foreground
 * change, or a blocked connection attempt), poll foreground
 * every [FAST_POLL_MS] instead of 500 ms, and hold the RST/ICMP
 * refusal for a blocked SYN/UDP packet briefly so the client's
 * retransmit can go direct once the TUN is rebuilt without it.
 * Outside the window everything is exactly as before: 500 ms
 * poll, immediate RST. Blocked-attempt triggers are throttled
 * so background retry spam cannot keep the fast poll alive.
 *
 * Pure and host-tested like the tracker. Thread-safe: blocked
 * attempts arrive on the TUN drain thread, switch events on the
 * main thread.
 */
class SwitchWindow {
    @Volatile private var fastUntilMs: Long = 0L
    private var lastAttemptMs: Long = Long.MIN_VALUE / 2

    /** A switch is happening (home/recents at [atMs], or fg change). */
    fun onSwitch(atMs: Long) {
        val until = atMs + SWITCH_WINDOW_MS
        if (until > fastUntilMs) fastUntilMs = until
    }

    fun isFast(nowMs: Long): Boolean = nowMs < fastUntilMs

    /**
     * A blocked app just tried to connect. Returns true when the
     * caller should recheck the foreground immediately (throttled);
     * also opens a short fast-poll window so a resumed event that
     * UsageStats records a few hundred ms late is still caught
     * before the client's retransmit.
     */
    @Synchronized
    fun onBlockedAttempt(nowMs: Long): Boolean {
        if (nowMs - lastAttemptMs < ATTEMPT_THROTTLE_MS) return false
        lastAttemptMs = nowMs
        val until = nowMs + ATTEMPT_WINDOW_MS
        if (until > fastUntilMs) fastUntilMs = until
        return true
    }

    companion object {
        const val FAST_POLL_MS = 100L
        const val SWITCH_WINDOW_MS = 3_000L
        const val ATTEMPT_WINDOW_MS = 1_500L
        const val ATTEMPT_THROTTLE_MS = 3_000L
        // Long enough for an immediate recheck + a few fast polls
        // to rebuild the TUN, short enough that a genuinely
        // blocked app still fails fast (its SYN retransmit then
        // re-enters the TUN and is refused there).
        const val REPLY_HOLD_MS = 700L
        const val MAX_HELD_REPLIES = 16
    }
}
