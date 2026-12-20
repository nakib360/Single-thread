package com.nakib.singlethread

import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.Telephony
import android.telecom.TelecomManager
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Local VPN guard: every blockable app EXCEPT the foreground app and
 * the whitelist is routed into the TUN interface; foreground and
 * whitelist apps bypass the VPN entirely and use the network directly.
 *
 * DNS is never blocked and never overridden (user requirement):
 *  - No addDnsServer() call: Android then uses the default network's
 *    DNS servers for the VPN network, i.e. exactly the phone's own
 *    DNS / Private DNS setting, whatever it is.
 *  - System UIDs are never routed into the TUN (see candidate filter),
 *    so the system resolver / Private DNS (DoT) validation traffic,
 *    which runs as system, bypasses the VPN untouched.
 *  - A blocked app doing its own DNS (UDP/TCP 53 or 853) has those
 *    packets forwarded unchanged to the server it chose; only its
 *    other traffic is refused (TCP RST / ICMP unreachable, fail-fast).
 *    Trade-off: blocked apps can still resolve names (and, in theory,
 *    tunnel over DNS) but cannot transfer normal data.
 *
 * INTERNET permission is declared only so those DNS packets can be
 * forwarded on protected sockets; nothing else is sent anywhere.
 */
class ThreadVpnService : VpnService() {

    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var tun: ParcelFileDescriptor? = null
    // Reply packets always go to the CURRENT TUN session through
    // this router; no connection captures a TUN output/fd (that
    // went stale across rebuilds and dropped upstream replies).
    private val tunRouter = PacketEngine.TunRouter()
    @Volatile private var running = false

    private var candidates: List<String> = emptyList()
    private var candidatesAt = 0L
    // Read on the drain thread too (held-reply check), hence volatile.
    @Volatile private var blockedNow: List<String>? = null
    // App-switch race window: fast foreground polls + brief RST
    // hold around a switch only; steady state unchanged.
    private val switchWindow = SwitchWindow()
    private var fastChainActive = false
    private val heldReplies = java.util.concurrent.atomic.AtomicInteger(0)
    // Foreground state machine (see ForegroundTracker): home /
    // launcher / recents never become foreground and clear the
    // previous app after a short grace, instead of the old
    // two-launcher-events rule that Home never satisfied.
    private val tracker = ForegroundTracker()
    private val foreground: String? get() = tracker.foreground
    private var homePackages: Set<String>? = null
    private var eventWatermark = 0L
    private val usageEvent = UsageEvents.Event()
    private var usageAccessOk = true
    private var usageFailSince = 0L
    private var lastDecisionFg: String? = null
    private var lastDecisionWhitelist: Set<String>? = null
    private var lastDecisionCandidates: List<String>? = null
    private var lastDecisionBlocked: List<String>? = null
    private var establishFailed = false

    // Pinned notification shows only allowed app names; repost only
    // when that text actually changes.
    private var lastNotifText: String? = null
    private val labelCache = HashMap<String, String>()
    @Volatile private var intentionalStop = false
    @Volatile private var tunDead = false
    private var watchdogAt = 0L
    private var lastHeartbeatAt = 0L

    // DNS forwarding + reply rate limiting.
    private val dnsExecutor = ThreadPoolExecutor(
        2, 8, 30, TimeUnit.SECONDS, ArrayBlockingQueue(64),
        { r -> Thread(r, "st-dns").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val tcpDns = ConcurrentHashMap<String, TcpDnsConn>()
    private val udpBuf = object : ThreadLocal<ByteArray>() {
        override fun initialValue() = ByteArray(65535)
    }
    @Volatile private var replyWindowStart = 0L
    @Volatile private var replyCount = 0

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { tick() }
            val interactive = runCatching {
                getSystemService(android.os.PowerManager::class.java)?.isInteractive
            }.getOrNull() ?: true
            handler.postDelayed(this, if (interactive) POLL_MS else POLL_MS_SCREEN_OFF)
        }
    }

    /**
     * Extra foreground checks during the switch window only.
     * A separate single chain (guarded by [fastChainActive]) so it
     * can never multiply the steady 500 ms poll chain; tick() is
     * idempotent (decision cache, rebuild only on change), so
     * overlapping with the regular poll is harmless.
     */
    private val fastTick = object : Runnable {
        override fun run() {
            val interactive = runCatching {
                getSystemService(android.os.PowerManager::class.java)?.isInteractive
            }.getOrNull() ?: true
            if (!running || !interactive ||
                !switchWindow.isFast(System.currentTimeMillis())
            ) {
                fastChainActive = false
                return
            }
            runCatching { tick() }
            if (running && switchWindow.isFast(System.currentTimeMillis())) {
                handler.postDelayed(this, SwitchWindow.FAST_POLL_MS)
            } else {
                fastChainActive = false
            }
        }
    }

    private fun startFastChain() {
        if (fastChainActive || !running) return
        fastChainActive = true
        handler.postDelayed(fastTick, SwitchWindow.FAST_POLL_MS)
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // Keep the VPN's underlying network current so DNS
            // inheritance / validation follow Wi-Fi <-> mobile switches
            // without rebuilding the TUN.
            runCatching { setUnderlyingNetworks(arrayOf(network)) }
        }
        override fun onLost(network: Network) {
            runCatching {
                val cm = getSystemService(ConnectivityManager::class.java)
                setUnderlyingNetworks(cm?.activeNetwork?.let { arrayOf(it) })
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopGuard()
            return START_NOT_STICKY
        }
        if ((intent?.action == ACTION_RESTART ||
                intent?.action == ACTION_WATCHDOG) &&
            !Prefs.enabled(this)
        ) {
            // Stale alarm after the user turned the guard off.
            cancelAlarms()
            stopSelf()
            return START_NOT_STICKY
        }
        intentionalStop = false
        Prefs.setReviveAttempts(this, 0)
        Prefs.setEnabled(this, true)
        alive = true
        Prefs.setHeartbeat(this, System.currentTimeMillis())
        runCatching { Prefs.setAlwaysOn(this, isAlwaysOn) }
        scheduleWatchdog()
        GuardJobService.schedulePeriodic(this)
        // A refused foreground promotion (OEM/notification state)
        // must not crash the start: the watchdog/job revive paths
        // remain armed and the next start retries promotion.
        runCatching { startForegroundCompat(notification()) }
            .onFailure { BootReceiver.scheduleResurrectAlarm(this, 30_000L) }
        if (!running) {
            running = true
            blockedNow = null
            eventWatermark = 0L
            runCatching {
                getSystemService(ConnectivityManager::class.java)
                    ?.registerDefaultNetworkCallback(networkCallback)
            }
            handler.post(poll)
        }
        return START_STICKY
    }

    override fun onRevoke() {
        // User turned the VPN off in system settings / another VPN took over.
        Prefs.setEnabled(this, false)
        alive = false
        Prefs.setHeartbeat(this, 0L)
        cancelAlarms()
        GuardJobService.cancelAll(this)
        stopGuard()
        super.onRevoke()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app from recents / clearing cache must not stop
        // the guard. The foreground service normally survives; if the
        // OEM kills it anyway, schedule a restart while still enabled.
        if (Prefs.enabled(this) && !intentionalStop) {
            scheduleRestart()
            GuardJobService.scheduleExpedited(this)
            runCatching { start(this) }
        }
        super.onTaskRemoved(rootIntent)
    }

    /**
     * Resurrection alarms. Root cause of "clearing the app kills the
     * guard": the old restart used an INEXACT alarm, and Android 12+
     * only lets an EXACT alarm start a foreground service from the
     * background — so after ColorOS killed the process on recents
     * clear, the restart silently threw
     * ForegroundServiceStartNotAllowedException and never came back.
     * Now: staggered exact alarms (2 s / 15 s / 60 s), each firing a
     * foreground-service PendingIntent, which is an exempt FGS start.
     */
    private fun scheduleRestart() {
        val delays = longArrayOf(2_000L, 15_000L, 60_000L)
        for (i in delays.indices) {
            scheduleExact(RESTART_REQ + i, ACTION_RESTART, delays[i])
        }
    }

    /**
     * Watchdog: while the guard runs, keep an exact alarm ~1 min in
     * the future. AlarmManager lives in system_server, so it survives
     * the process being killed (even when onDestroy/onTaskRemoved
     * never run, e.g. OEM force-kill on "clear all"). When it fires
     * and the guard is still enabled, the service comes back; if it
     * was already running, onStartCommand just re-arms the watchdog.
     */
    private fun scheduleWatchdog() {
        val now = System.currentTimeMillis()
        if (now - watchdogAt < 20_000L) return
        watchdogAt = now
        scheduleExact(WATCHDOG_REQ, ACTION_WATCHDOG, WATCHDOG_MS)
    }

    private fun scheduleExact(req: Int, action: String, delayMs: Long) {
        runCatching {
            val am = getSystemService(AlarmManager::class.java) ?: return
            // Fire a broadcast, not a bare FGS PendingIntent:
            // receiving an exact alarm is an exempt FGS start, and
            // BootReceiver then starts the service. ColorOS treated
            // the direct FGS PendingIntent as a blocked background
            // start after recents clear.
            val pending = PendingIntent.getBroadcast(
                this, req,
                Intent(this, BootReceiver::class.java)
                    .setAction(BootReceiver.ACTION_RESURRECT),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val at = System.currentTimeMillis() + delayMs
            if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending)
            }
        }
    }

    private fun cancelAlarms() {
        runCatching {
            val am = getSystemService(AlarmManager::class.java) ?: return
            // PendingIntent identity includes the action, so cancel
            // each request code with its own action.
            val alarms = arrayOf(
                RESTART_REQ to ACTION_RESTART,
                RESTART_REQ + 1 to ACTION_RESTART,
                RESTART_REQ + 2 to ACTION_RESTART,
                WATCHDOG_REQ to ACTION_WATCHDOG
            )
            for ((req, _) in alarms) {
                val pending = PendingIntent.getBroadcast(
                    this, req,
                    Intent(this, BootReceiver::class.java)
                        .setAction(BootReceiver.ACTION_RESURRECT),
                    PendingIntent.FLAG_IMMUTABLE or
                        PendingIntent.FLAG_NO_CREATE
                )
                if (pending != null) {
                    am.cancel(pending)
                    pending.cancel()
                }
            }
        }
    }

    override fun onDestroy() {
        alive = false
        running = false
        handler.removeCallbacks(poll)
        handler.removeCallbacks(fastTick)
        fastChainActive = false
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        }
        closeTun()
        dnsExecutor.shutdownNow()
        if (Prefs.enabled(this) && !intentionalStop) {
            scheduleRestart()
            GuardJobService.scheduleExpedited(this)
        }
        super.onDestroy()
    }

    private fun stopGuard() {
        intentionalStop = true
        Prefs.setEnabled(this, false)
        alive = false
        Prefs.setHeartbeat(this, 0L)
        cancelAlarms()
        GuardJobService.cancelAll(this)
        running = false
        handler.removeCallbacks(poll)
        handler.removeCallbacks(fastTick)
        fastChainActive = false
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        }
        closeTun()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun tick() {
        scheduleWatchdog()
        val tickNow = System.currentTimeMillis()
        if (tickNow - lastHeartbeatAt >= HEARTBEAT_MS) {
            lastHeartbeatAt = tickNow
            Prefs.setHeartbeat(this, tickNow)
        }
        val now = System.currentTimeMillis()
        usageAccessOk = hasUsageAccess()
        if (!usageAccessOk) {
            // Fail open: without Usage access we cannot know the
            // foreground app, and blocking everything would look like
            // "internet is dead / app not working". Notification tells
            // the user to grant it.
            if (tun != null) closeTun()
            blockedNow = null
            maybeNotify()
            return
        }
        if (candidatesAt == 0L || now - candidatesAt > CANDIDATES_TTL_MS) {
            // PackageManager failure keeps the previous list and
            // retries after the TTL, not on every 0.5 s poll.
            runCatching { blockablePackages() }
                .onSuccess { candidates = it }
            candidatesAt = now
        }
        val fgBefore = foreground
        updateForeground(now)
        if (foreground != fgBefore) {
            // Just switched apps: keep checking fast for a few
            // seconds so a rapid second switch (or the new app's
            // first requests) is caught without the 500 ms wait.
            switchWindow.onSwitch(now)
            startFastChain()
        }
        // Belt and braces: a home/launcher/recents surface must
        // never be the "online app" — not in the notification and
        // not in the blocking decision — even if an event ever
        // slips past classify() (e.g. recents resumed arriving
        // after the real app's event during a launcher transition
        // on an OEM build whose recents package/label we do not
        // recognise yet). The real app's own resumed event then
        // sets the foreground and its real name shows.
        val fg = foreground?.takeUnless { isHomePackage(it) }
        val whitelist = Prefs.whitelist(this)
        val blocked = if (fg == lastDecisionFg &&
            whitelist == lastDecisionWhitelist &&
            candidates === lastDecisionCandidates && lastDecisionBlocked != null
        ) {
            lastDecisionBlocked!!
        } else {
            RustCore.blocked(fg, whitelist, candidatesJoined()).also {
                lastDecisionFg = fg
                lastDecisionWhitelist = whitelist
                lastDecisionCandidates = candidates
                lastDecisionBlocked = it
            }
        }
        if (blocked != blockedNow || (tunDead && blocked.isNotEmpty())) {
            // Only remember the set when the TUN actually took it, so a
            // failed establish() (consent momentarily unavailable) is
            // retried next poll instead of silently never blocking.
            if (rebuild(blocked)) {
                tunDead = false
                // All blocked packages vanished (added==0, no TUN):
                // do not remember the set, retry when candidates refresh.
                blockedNow = if (blocked.isNotEmpty() && tun == null) null else blocked
                establishFailed = false
            } else {
                establishFailed = true
            }
        }
        maybeNotify()
    }

    private var candidatesJoinedCache: String = ""
    private var candidatesJoinedFor: List<String>? = null

    private fun candidatesJoined(): String {
        if (candidatesJoinedFor !== candidates) {
            candidatesJoinedFor = candidates
            candidatesJoinedCache = candidates.joinToString("\n")
        }
        return candidatesJoinedCache
    }

    private fun maybeNotify() {
        val text = allowedNamesText()
        if (text == lastNotifText) return
        lastNotifText = text
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, notification(text))
        }
    }

    /**
     * Names of apps currently allowed online — nothing else.
     * Notification text is always English, regardless of the in-app
     * EN/বাংলা toggle (that toggle only affects the app UI).
     */
    private fun allowedNamesText(): String {
        if (!usageAccessOk) {
            return "⚠ Grant Usage access — guard paused"
        }
        if (establishFailed) {
            return "⚠ Grant VPN permission — guard paused"
        }
        val names = LinkedHashSet<String>()
        // Home / launcher / recents never appear by name here,
        // even if an old whitelist entry still contains one.
        foreground?.takeUnless { isHomePackage(it) }
            ?.let { names.add(appLabel(it)) }
        for (pkg in Prefs.whitelist(this).sorted()) {
            if (!isHomePackage(pkg)) names.add(appLabel(pkg))
        }
        if (names.isEmpty()) {
            return "No app is online"
        }
        val joined = names.joinToString(", ")
        return "Online: $joined"
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(AppOpsManager::class.java) ?: return false
        return ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName
        ) == AppOpsManager.MODE_ALLOWED
    }

    private fun updateForeground(now: Long) {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        // Seed once from the last 5 minutes (service start / restart),
        // then only scan new events with a small overlap. Scanning a
        // long window every poll would churn CPU on a 2 GB phone.
        // The tracker deduplicates the overlap replay.
        val from = if (eventWatermark == 0L) now - SEED_WINDOW_MS
        else maxOf(eventWatermark - EVENT_OVERLAP_MS, now - SEED_WINDOW_MS)
        val events = runCatching { usm.queryEvents(from, now) }.getOrNull()
        if (events == null) {
            // Safe-state policy: a failing UsageStats query must not
            // preserve the old foreground app's access forever. After
            // a grace period, treat foreground as unknown (only the
            // whitelist stays online) until queries succeed again.
            // (Usage access fully revoked is handled in tick() as
            // fail-open, unchanged.)
            if (usageFailSince == 0L) usageFailSince = now
            if (now - usageFailSince > USAGE_FAIL_GRACE_MS) tracker.clear()
            return
        }
        usageFailSince = 0L
        val event = usageEvent
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    val surface = classify(event.packageName)
                    if (surface == ForegroundTracker.Surface.HOME) {
                        // Passing through launcher/recents: an app
                        // is likely about to open. Open the switch
                        // window from the event's own timestamp so
                        // overlap replays cannot extend it forever.
                        switchWindow.onSwitch(event.timeStamp)
                        startFastChain()
                    }
                    tracker.onEvent(surface, event.packageName, event.timeStamp)
                }
                // Screen off / lock: nobody is foreground; the last
                // app must not keep syncing all night.
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN -> tracker.onEvent(
                    ForegroundTracker.Surface.SCREEN_OFF, null, event.timeStamp)
            }
        }
        val wasSeed = eventWatermark == 0L
        eventWatermark = now
        // Time-based transition: home/recents grace expiry clears
        // the previous app even though no new event arrives. This
        // is the realtime home-screen fix: the old code waited for
        // a second distinct launcher event that Home never sends.
        tracker.evaluate(now)
        if (wasSeed && !tracker.seenAny) seedForegroundFromStats(usm, now)
    }

    private fun classify(pkg: String?): ForegroundTracker.Surface = when {
        pkg == null || pkg == packageName -> ForegroundTracker.Surface.TRANSIENT
        isHomePackage(pkg) -> ForegroundTracker.Surface.HOME
        isTransientPackage(pkg) -> ForegroundTracker.Surface.TRANSIENT
        else -> ForegroundTracker.Surface.APP
    }

    /**
     * Restart seed fallback: if no relevant event exists in the
     * seed window (user has been in one app for >5 min), infer
     * the foreground app from lastTimeVisible so the app in front
     * is not blocked until the next switch. Home/recents never seed.
     */
    private fun seedForegroundFromStats(usm: UsageStatsManager, now: Long) {
        runCatching {
            val stats = usm.queryUsageStats(
                UsageStatsManager.INTERVAL_DAILY, now - 24 * 3600_000L, now)
            val best = stats
                ?.filter { classify(it.packageName) == ForegroundTracker.Surface.APP }
                ?.maxByOrNull { it.lastTimeVisible }
            if (best != null && best.lastTimeVisible > 0L) {
                tracker.seed(best.packageName)
            }
        }
    }

    /** Dialogs/system surfaces over an app must not steal its access. */
    private fun isTransientPackage(pkg: String?): Boolean {
        if (pkg == null || pkg == packageName) return true
        return pkg == "com.android.systemui" ||
            pkg == "com.android.permissioncontroller" ||
            pkg == "com.google.android.permissioncontroller" ||
            pkg == "com.android.packageinstaller" ||
            pkg == "com.google.android.packageinstaller"
    }

    /**
     * Home screen, launcher and recents surfaces. The resolved
     * home package alone is not enough: on ColorOS/Realme the
     * recents UI is a separate component labelled "Quickstep"
     * whose package is not the home activity's, and the old code
     * treated it as a regular app and showed it online. Match
     * every package that can handle HOME, known launcher/recents
     * packages, any package naming itself quickstep/launcher,
     * and the exact "Quickstep" label as a last resort.
     */
    private fun isHomePackage(pkg: String, checkLabel: Boolean = true): Boolean {
        if (pkg in homePackages()) return true
        return ForegroundTracker.isHomeSurface(
            pkg, if (checkLabel) appLabel(pkg) else null)
    }

    private fun homePackages(): Set<String> {
        homePackages?.let { return it }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val found = runCatching {
            packageManager.queryIntentActivities(
                intent, PackageManager.MATCH_ALL
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
        val resolved = runCatching {
            packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
        }.getOrNull()
        return (found + listOfNotNull(resolved)).also { homePackages = it }
    }

    /**
     * Apps that may be routed into the blackhole. The filter is the
     * DNS fix as much as the working fix:
     *
     * VPN routing is per-UID. The old build listed EVERY package with
     * INTERNET permission, including system packages sharing
     * android.uid.system (1000) and other shared UIDs. Adding any one
     * of them routed the whole shared UID — including system_server
     * connectivity / Private DNS validation — into the TUN, so
     * Private DNS showed "Couldn't connect" and other system traffic
     * died with it. Now only packages with their own app UID
     * (>= FIRST_APPLICATION_UID, no sharedUserId) can be blocked, so
     * system, resolver and telephony traffic never enters the TUN.
     *
     * Also never blocked: Google Play services / framework (the
     * foreground app's push, maps and sign-in run through them —
     * blocking them made the foreground app look broken), the
     * launcher, and the default dialer / SMS app (calls and texts).
     */
    private fun blockablePackages(): List<String> {
        val exempt = HashSet<String>()
        exempt.add(packageName)
        // Launcher / home / recents (incl. Quickstep) never blocked.
        exempt.addAll(homePackages())
        exempt.addAll(ForegroundTracker.KNOWN_HOME_PACKAGES)
        runCatching {
            getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()?.let { exempt.add(it) }
        runCatching { Telephony.Sms.getDefaultSmsPackage(this) }
            .getOrNull()?.let { exempt.add(it) }

        return packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName !in exempt && !isHomePackage(it.packageName, checkLabel = false) }
            .filter { it.uid >= Process.FIRST_APPLICATION_UID }
            .filter { !isEssentialPackage(it.packageName) }
            .filter {
                runCatching {
                    packageManager.getPackageInfo(it.packageName, 0).sharedUserId == null
                }.getOrDefault(false)
            }
            .filter {
                packageManager.checkPermission(
                    android.Manifest.permission.INTERNET, it.packageName
                ) == PackageManager.PERMISSION_GRANTED
            }
            .map { it.packageName }
    }

    private fun isEssentialPackage(pkg: String): Boolean {
        if (pkg == "com.google.android.gms" || pkg == "com.google.android.gsf" ||
            pkg == "com.android.vending" || pkg == "android" ||
            pkg == "com.android.systemui" || pkg == "com.android.settings"
        ) return true
        return ESSENTIAL_PREFIXES.any { pkg.startsWith(it) }
    }

    /** Returns true when the TUN now reflects [blocked] (or none needed). */
    private fun rebuild(blocked: List<String>): Boolean {
        if (blocked.isEmpty()) {
            closeTun()
            return true
        }
        val builder = Builder()
            .setSession("Single Thread")
            .addAddress("10.111.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addAddress("fd00:111::2", 128)
            .addRoute("::", 0)
            // Deliberately NO addDnsServer(): per Android docs, "If
            // none is set, the DNS servers of the default network will
            // be used" — the phone's own DNS / Private DNS setting,
            // exactly as without this app. Hardcoding any server here
            // (the previous build used AdGuard IPs) overrides the
            // user's DNS, which they explicitly forbade.
            // No allowBypass() either: it would let blocked apps bind
            // to the underlying network and escape the guard.
            .setMtu(1500)
            .setBlocking(true)
        var added = 0
        for (pkg in blocked) {
            try {
                // "Allowed" = allowed into the VPN = blocked here.
                // Everyone else bypasses and uses the network directly.
                builder.addAllowedApplication(pkg)
                added++
            } catch (e: Exception) {
                // Package vanished between listing and rebuild; skip it.
            }
        }
        if (added == 0) {
            closeTun()
            return true
        }
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            builder.setUnderlyingNetworks(cm?.activeNetwork?.let { arrayOf(it) })
        }
        val newTun = try {
            builder.establish()
        } catch (e: Exception) {
            null
        } ?: return false // consent unavailable; retry next poll
        val old = tun
        tun = newTun
        // Install the new session BEFORE closing the old fd:
        // installing retires the old session, so async writers
        // (TCP DNS reader threads) immediately route replies to
        // the new TUN instead of the stale one, without waiting
        // for another client packet. Existing TCP DNS connections
        // survive the rebuild.
        val newOutput = FileOutputStream(newTun.fileDescriptor)
        tunRouter.install { packet -> runCatching { newOutput.write(packet) } }
        startDrain(newTun)
        old?.let { runCatching { it.close() } }
        return true
    }

    // ------------------------------------------------------------ TUN I/O

    private fun startDrain(fd: ParcelFileDescriptor) {
        thread(isDaemon = true, name = "st-drain") {
            val input = FileInputStream(fd.fileDescriptor)
            val buf = ByteArray(32767)
            try {
                while (running && tun === fd) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    // Rust core parses, classifies and crafts any
                    // RST/ICMP reply; Kotlin only does socket I/O.
                    // One malformed packet / handler failure must
                    // never kill the drain thread (and with it the
                    // guard): isolate each packet.
                    val p = runCatching { PacketEngine.process(buf, n) }
                        .getOrNull() ?: continue
                    runCatching {
                    when (p.kind) {
                        PacketEngine.Kind.DNS_UDP ->
                            runCatching {
                                dnsExecutor.execute { forwardUdpDns(p) }
                            } // saturated: drop query, client retries
                        PacketEngine.Kind.DNS_TCP -> handleTcpDns(p)
                        PacketEngine.Kind.TCP_RST, PacketEngine.Kind.UDP_ICMP ->
                            refuseBlocked(p)
                        PacketEngine.Kind.DROP -> Unit
                    }
                    }
                }
            } catch (e: Exception) {
                // fd closed during rebuild/stop: normal.
            } finally {
                // If this drain died while it was still the live TUN
                // (tunnel torn down under us), flag it so the next
                // poll re-establishes instead of silently not guarding.
                if (running && tun === fd) tunDead = true
            }
        }
    }

    /**
     * Refuse a blocked app's packet (TCP RST / UDP ICMP), with one
     * switch-race exception: a fresh connection attempt (TCP SYN
     * or a UDP packet) may belong to an app the user just opened
     * whose resumed event the poll has not seen yet. Refusing it
     * instantly is what made the just-opened app show
     * "not connected". So during the switch window, recheck the
     * foreground immediately and hold the refusal briefly: if
     * the blocked set changes meanwhile (the app turned out to be
     * foreground and the TUN was rebuilt without it), drop the
     * refusal and the client's retransmit goes direct; if nothing
     * changed, send the refusal as before, just
     * [SwitchWindow.REPLY_HOLD_MS] later. Outside the window, and
     * for non-SYN TCP packets, refusal is immediate exactly as
     * before. Held replies are bounded so a spamming app cannot
     * queue unbounded work on the main thread.
     */
    private fun refuseBlocked(p: PacketEngine.Parsed) {
        val reply = p.reply ?: return
        val freshAttempt = p.kind == PacketEngine.Kind.UDP_ICMP ||
            (p.isSyn && !p.isAck)
        val now = System.currentTimeMillis()
        val trigger = freshAttempt && switchWindow.onBlockedAttempt(now)
        if (!freshAttempt || !switchWindow.isFast(now) ||
            heldReplies.get() >= SwitchWindow.MAX_HELD_REPLIES
        ) {
            if (replyAllowed()) writeTun(reply)
            return
        }
        if (trigger) {
            // Immediate foreground recheck on the main thread,
            // then fast polls for the rest of the window.
            handler.post {
                if (running) {
                    runCatching { tick() }
                    startFastChain()
                }
            }
        }
        val capturedBlocked = blockedNow
        heldReplies.incrementAndGet()
        handler.postDelayed({
            heldReplies.decrementAndGet()
            // Blocked set changed while holding: the app is no
            // longer blocked (or the guard restarted) — its
            // retransmit must not be refused by a stale reply.
            if (running && blockedNow === capturedBlocked &&
                replyAllowed()
            ) {
                writeTun(reply)
            }
        }, SwitchWindow.REPLY_HOLD_MS)
    }

    /** Bound RST/ICMP replies so a spamming app cannot make us flood. */
    private fun replyAllowed(): Boolean {
        val now = System.currentTimeMillis()
        if (now - replyWindowStart >= 1000) {
            replyWindowStart = now
            replyCount = 0
        }
        return ++replyCount <= MAX_REPLIES_PER_SEC
    }

    /**
     * Write a reply to the current TUN session, whichever rebuild
     * generation that is right now. Writers never capture a TUN
     * fd: a captured fd goes stale on rebuild and the reply would
     * be discarded (the 1.1.6 TCP DNS lifecycle bug).
     */
    private fun writeTun(packet: ByteArray) {
        tunRouter.write(packet)
    }

    /** Forward one UDP DNS query unchanged to the server the app chose. */
    private fun forwardUdpDns(p: PacketEngine.Parsed) {
        if (!running) return
        // No stale-session check on the query's TUN generation:
        // the reply is routed to the current session by writeTun,
        // so a rebuild mid-query no longer loses the answer. If
        // the guard stopped meanwhile, the router has no session
        // and the reply is dropped there.
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (!protect(socket)) return
            socket.soTimeout = DNS_TIMEOUT_MS
            val dst = InetAddress.getByAddress(p.dst)
            socket.connect(InetSocketAddress(dst, p.dstPort))
            socket.send(DatagramPacket(p.payload, p.payload.size))
            val buf = udpBuf.get()!!
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            var payload = buf.copyOf(reply.length)
            if (payload.size > MAX_UDP_DNS_REPLY && payload.size >= 4) {
                // Too big for the TUN MTU: standard DNS truncation —
                // set TC bit and cut, so the client retries over TCP
                // instead of receiving a silently dropped/corrupt reply.
                payload = payload.copyOf(MAX_UDP_DNS_REPLY)
                payload[2] = (payload[2].toInt() or 0x02).toByte()
            }
            writeTun(PacketEngine.udpReply(p, payload))
        } catch (e: Exception) {
            // Server unreachable / timeout: app retries as it would
            // on a flaky network. Never substitute another DNS server.
        } finally {
            runCatching { socket?.close() }
        }
    }

    // ------------------------------------------------- TCP DNS forwarding
    // Minimal TCP proxy for port 53/853 only, so app-direct plain DNS
    // over TCP and DNS-over-TLS also pass unchanged. System Private
    // DNS never reaches here (system UID bypasses the TUN).

    private class TcpDnsConn(
        @Volatile var template: PacketEngine.Parsed,
        clientSeqNext: Long,
        @Volatile var serverSeqNext: Long
    ) {
        @Volatile var socket: Socket? = null
        @Volatile var closed = false
        // In-order reassembly of the client byte stream; expected =
        // next client seq wanted (the ACK we send). The old proxy
        // forwarded out-of-order segments as if contiguous.
        val reorder = PacketEngine.TcpReorderBuffer(clientSeqNext)
        val pending = ArrayList<ByteArray>()
        var pendingBytes = 0
        @Volatile var finReceived = false
        @Volatile var clientIsn: Long = -1
        @Volatile var serverIsn: Long = -1
        @Volatile var queuedBytes = 0
        @Volatile var finAcked = false
        // Server-to-client reliability: segments sent but not yet
        // ACKed by the client, for retransmission on duplicate ACK
        // or timeout. Bounded; DNS answers are small.
        val unacked = ArrayList<Pair<Long, ByteArray>>() // seq -> bytes
        @Volatile var clientAcked: Long = serverSeqNext
        @Volatile var dupAcks = 0
        @Volatile var lastSentAt = 0L
        // Serializes upstream writes so DNS bytes can never reorder.
        val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "st-dns-w").apply { isDaemon = true }
        }
    }

    private fun handleTcpDns(p: PacketEngine.Parsed) {
        val key = tcpKey(p)
        if (p.isRst) {
            tcpDns.remove(key)?.let { closeTcpDns(it) }
            return
        }
        if (p.isSyn && !p.isAck) {
            var existing = tcpDns[key]
            if (existing != null && existing.clientIsn != p.tcpSeq) {
                // Port reuse with a new ISN: the old conn is dead;
                // close it so the new connection can proceed.
                tcpDns.remove(key, existing)
                closeTcpDns(existing)
                existing = null
            }
            if (existing != null) {
                // SYN retransmit: resend SYN-ACK (routed to the
                // current TUN session by writeTun).
                existing.template = p
                if (existing.socket != null) {
                    writeTun(PacketEngine.tcpSegment(
                        p, existing.serverIsn,
                        existing.reorder.expected,
                        PacketEngine.FLAG_SYN or PacketEngine.FLAG_ACK, ByteArray(0)))
                }
                return
            }
            if (tcpDns.size >= MAX_TCP_DNS) {
                writeTun(PacketEngine.tcpRst(p))
                return
            }
            val isn = java.security.SecureRandom().nextInt().toLong() and 0xFFFFFFFFL
            val conn = TcpDnsConn(p,
                clientSeqNext = (p.tcpSeq + 1) and 0xFFFFFFFFL,
                serverSeqNext = (isn + 1) and 0xFFFFFFFFL)
            conn.clientIsn = p.tcpSeq
            conn.serverIsn = isn
            tcpDns[key] = conn
            runCatching { dnsExecutor.execute { connectTcpDns(key, conn, isn) } }
                .onFailure {
                    // Executor saturated: fail fast with RST instead of
                    // leaving a zombie conn occupying a slot forever.
                    tcpDns.remove(key, conn)
                    writeTun(PacketEngine.tcpRst(p))
                    closeTcpDns(conn)
                }
            return
        }
        val conn = tcpDns[key]
        if (conn == null) {
            if (replyAllowed()) writeTun(PacketEngine.tcpRst(p))
            return
        }
        conn.template = p

        // Client ACK of server data: advance the unacked window;
        // repeated duplicate ACKs trigger fast retransmit.
        if (p.isAck) onClientAck(conn, p.tcpAck)

        if (p.payload.isNotEmpty()) {
            val deliverable = synchronized(conn) {
                conn.reorder.offer(p.tcpSeq, p.payload)
            }
            if (deliverable == null) {
                // Reorder bound exceeded: reset rather than grow.
                tcpDns.remove(key)
                writeTun(PacketEngine.tcpRst(p))
                closeTcpDns(conn)
                return
            }
            if (deliverable.isNotEmpty()) {
                val overflow = synchronized(conn) {
                    val s = conn.socket
                    if (s == null) {
                        if (conn.pendingBytes + deliverable.size > MAX_TCP_PENDING) true
                        else {
                            conn.pending.add(deliverable)
                            conn.pendingBytes += deliverable.size
                            false
                        }
                    } else if (conn.queuedBytes + deliverable.size > MAX_TCP_PENDING) {
                        true // upstream too slow: reset, do not buffer forever
                    } else {
                        conn.queuedBytes += deliverable.size
                        val queued = deliverable.size
                        val submitted = runCatching { conn.writer.execute {
                            synchronized(conn) { conn.queuedBytes -= queued }
                            val ok = runCatching {
                                s.getOutputStream().write(deliverable)
                                s.getOutputStream().flush()
                            }.isSuccess
                            if (!ok && !conn.closed) {
                                tcpDns.remove(key, conn)
                                writeTun(PacketEngine.tcpRst(conn.template))
                                closeTcpDns(conn)
                            }
                        } }
                        submitted.isFailure
                    }
                }
                if (overflow) {
                    tcpDns.remove(key, conn)
                    writeTun(PacketEngine.tcpRst(p))
                    closeTcpDns(conn)
                    return
                }
            }
            writeTun(PacketEngine.tcpSegment(
                p, conn.serverSeqNext, conn.reorder.expected,
                PacketEngine.FLAG_ACK, ByteArray(0)))
        }
        if (p.isFin && !conn.finReceived) {
            // FIN consumes one sequence number, once only: a
            // retransmitted FIN must not advance the ACK again.
            val finSeq = (p.tcpSeq + p.payload.size) and 0xFFFFFFFFL
            if (seqDiff(finSeq, conn.reorder.expected) <= 0) {
                conn.finReceived = true
                writeTun(PacketEngine.tcpSegment(
                    p, conn.serverSeqNext,
                    (conn.reorder.expected + 1) and 0xFFFFFFFFL,
                    PacketEngine.FLAG_ACK, ByteArray(0)))
                synchronized(conn) {
                    // If upstream is not connected yet, connectTcpDns
                    // half-closes after flushing pending bytes.
                    runCatching { conn.socket?.shutdownOutput() }
                }
            }
        }
    }

    /** Track client ACKs; 3 duplicate ACKs retransmit oldest unacked. */
    private fun onClientAck(conn: TcpDnsConn, ack: Long) {
        var retransmit: Pair<Long, ByteArray>? = null
        synchronized(conn) {
            val advanced = seqDiff(ack, conn.clientAcked)
            if (advanced > 0 && seqDiff(conn.serverSeqNext, ack) >= 0) {
                conn.clientAcked = ack
                conn.dupAcks = 0
                val it = conn.unacked.iterator()
                while (it.hasNext()) {
                    val (seq, data) = it.next()
                    if (seqDiff(ack, (seq + data.size) and 0xFFFFFFFFL) >= 0) it.remove()
                }
            } else if (advanced == 0 && conn.unacked.isNotEmpty()) {
                if (++conn.dupAcks >= 3) {
                    conn.dupAcks = 0
                    retransmit = conn.unacked.firstOrNull()
                }
            }
        }
        retransmit?.let { (seq, data) ->
            writeTun(PacketEngine.tcpSegment(
                conn.template, seq, conn.reorder.expected,
                PacketEngine.FLAG_PSH or PacketEngine.FLAG_ACK, data))
            conn.lastSentAt = System.currentTimeMillis()
        }
    }

    /** Signed distance a-b in 32-bit sequence space, clamped. */
    private fun seqDiff(a: Long, b: Long): Int {
        var d = (a - b) and 0xFFFFFFFFL
        if (d >= 0x80000000L) d -= 0x100000000L
        return d.toInt()
    }

    private fun connectTcpDns(key: String, conn: TcpDnsConn, isn: Long) {
        val p = conn.template
        var socket: Socket? = null
        try {
            socket = Socket()
            if (!protect(socket!!)) throw IllegalStateException("protect failed")
            socket!!.tcpNoDelay = true
            socket!!.connect(
                InetSocketAddress(InetAddress.getByAddress(p.dst), p.dstPort),
                DNS_TIMEOUT_MS
            )
            synchronized(conn) {
                if (conn.closed) {
                    runCatching { socket.close() }
                    return
                }
                conn.socket = socket
                for (chunk in conn.pending) socket!!.getOutputStream().write(chunk)
                conn.pending.clear()
                conn.pendingBytes = 0
                socket!!.getOutputStream().flush()
                // FIN arrived before connect finished: half-close now
                // that pending bytes are flushed (was silently lost).
                if (conn.finReceived) runCatching { socket!!.shutdownOutput() }
            }
            writeTun(PacketEngine.tcpSegment(
                conn.template, isn, conn.reorder.expected,
                PacketEngine.FLAG_SYN or PacketEngine.FLAG_ACK, ByteArray(0)))
            thread(isDaemon = true, name = "st-dns-tcp") {
                val buf = ByteArray(4096)
                var lastActivity = System.currentTimeMillis()
                try {
                    socket!!.soTimeout = 1000
                    while (!conn.closed) {
                        val n = try {
                            socket!!.getInputStream().read(buf)
                        } catch (e: java.net.SocketTimeoutException) {
                            // Retransmit oldest unacked segment if the
                            // client has not ACKed for a while (TUN
                            // packet loss); give up after idle timeout.
                            val now = System.currentTimeMillis()
                            if (now - lastActivity > TCP_DNS_TIMEOUT_MS) break
                            val oldest = synchronized(conn) { conn.unacked.firstOrNull() }
                            if (oldest != null && now - conn.lastSentAt > 1000) {
                                writeTun(PacketEngine.tcpSegment(
                                    conn.template, oldest.first, conn.reorder.expected,
                                    PacketEngine.FLAG_PSH or PacketEngine.FLAG_ACK,
                                    oldest.second))
                                conn.lastSentAt = now
                            }
                            continue
                        }
                        if (n < 0) break
                        lastActivity = System.currentTimeMillis()
                        var off = 0
                        while (off < n) {
                            val len = minOf(1200, n - off)
                            val chunk = buf.copyOfRange(off, off + len)
                            val seq = conn.serverSeqNext
                            synchronized(conn) {
                                conn.unacked.add(seq to chunk)
                                // Bound memory: drop tracking (not data)
                                // beyond the cap; client ACKs still work.
                                while (conn.unacked.size > MAX_UNACKED_SEGS) {
                                    conn.unacked.removeAt(0)
                                }
                            }
                            writeTun(PacketEngine.tcpSegment(
                                conn.template, seq, conn.reorder.expected,
                                PacketEngine.FLAG_PSH or PacketEngine.FLAG_ACK, chunk))
                            conn.serverSeqNext =
                                (conn.serverSeqNext + len) and 0xFFFFFFFFL
                            conn.lastSentAt = System.currentTimeMillis()
                            off += len
                        }
                    }
                } catch (e: Exception) {
                    // timeout / reset: close below
                } finally {
                    if (!conn.closed) {
                        writeTun(PacketEngine.tcpSegment(
                            conn.template, conn.serverSeqNext, conn.reorder.expected,
                            PacketEngine.FLAG_FIN or PacketEngine.FLAG_ACK, ByteArray(0)))
                        conn.serverSeqNext =
                            (conn.serverSeqNext + 1) and 0xFFFFFFFFL
                    }
                    tcpDns.remove(key, conn)
                    closeTcpDns(conn)
                }
            }
        } catch (e: Exception) {
            runCatching { socket?.close() }
            tcpDns.remove(key, conn)
            if (!conn.closed) {
                writeTun(PacketEngine.tcpRst(conn.template))
            }
            closeTcpDns(conn)
        }
    }

    private fun closeTcpDns(conn: TcpDnsConn) {
        conn.closed = true
        conn.writer.shutdownNow()
        runCatching { conn.socket?.close() }
    }

    private fun tcpKey(p: PacketEngine.Parsed): String =
        p.src.joinToString(".") { (it.toInt() and 0xFF).toString() } +
            ":" + p.srcPort + ">" +
            p.dst.joinToString(".") { (it.toInt() and 0xFF).toString() } +
            ":" + p.dstPort

    private fun closeTun() {
        val old = tun
        tun = null
        tunRouter.retireCurrent()
        for (conn in tcpDns.values) closeTcpDns(conn)
        tcpDns.clear()
        old?.let { runCatching { it.close() } }
    }

    // ------------------------------------------------------- notification

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Single Thread", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun notification(text: String = allowedNamesText()): Notification {
        lastNotifText = text
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_single_thread)
            .setContentTitle("Single Thread")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun appLabel(pkg: String): String {
        if (labelCache.size > 64) labelCache.clear()
        return labelCache.getOrPut(pkg) {
        runCatching {
            val info: ApplicationInfo = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(pkg.substringAfterLast('.'))
        }
    }

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        const val ACTION_STOP = "com.nakib.singlethread.STOP"
        const val ACTION_RESTART = "com.nakib.singlethread.RESTART"
        const val ACTION_WATCHDOG = "com.nakib.singlethread.WATCHDOG"
        private const val CHANNEL = "guard"
        private const val NOTIF_ID = 1
        private const val POLL_MS = 500L
        private const val POLL_MS_SCREEN_OFF = 5000L
        private const val SEED_WINDOW_MS = 300_000L
        private const val EVENT_OVERLAP_MS = 5_000L
        private const val CANDIDATES_TTL_MS = 300_000L
        private const val DNS_TIMEOUT_MS = 5_000
        private const val TCP_DNS_TIMEOUT_MS = 30_000
        private const val MAX_TCP_DNS = 32
        private const val MAX_TCP_PENDING = 64 * 1024
        private const val MAX_UNACKED_SEGS = 64
        private const val MAX_UDP_DNS_REPLY = 1400
        private const val MAX_REPLIES_PER_SEC = 200
        private const val RESTART_REQ = 42
        private const val WATCHDOG_REQ = 45
        private const val WATCHDOG_MS = 60_000L
        private const val HEARTBEAT_MS = 15_000L
        private const val USAGE_FAIL_GRACE_MS = 10_000L

        /**
         * True only while this process's guard service is actually
         * running. The UI combines this with the persisted heartbeat
         * so it can never show a false "Guard is ON" after an OEM
         * kill. Same process as MainActivity by design: a separate
         * :vpn process would cost extra RAM on a 2 GB phone, make
         * SharedPreferences stale across processes, and ColorOS
         * kills the whole package on recents clear anyway.
         */
        @Volatile var alive = false
            private set

        // System connectivity stack: never routed into the blackhole,
        // or network validation and Private DNS checks break. (The
        // UID filter already excludes these; prefixes are belt and
        // braces for module packages with app-range UIDs.)
        private val ESSENTIAL_PREFIXES = listOf(
            "com.android.networkstack",
            "com.google.android.networkstack",
            "com.android.connectivity",
            "com.android.captiveportallogin",
            "com.google.android.captiveportallogin",
            "com.android.modulemetadata",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller"
        )

        /**
         * Drop any notification posted by a previous app version.
         * After an update the old ongoing notification can outlive
         * the old process on some OEM builds (its text then never
         * refreshes), so BootReceiver cancels it on
         * MY_PACKAGE_REPLACED and the restarted guard posts a fresh
         * one from current code.
         */
        fun cancelStaleNotification(ctx: Context) {
            runCatching {
                ctx.getSystemService(NotificationManager::class.java)
                    ?.cancel(NOTIF_ID)
            }
        }

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, ThreadVpnService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(
                Intent(ctx, ThreadVpnService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
