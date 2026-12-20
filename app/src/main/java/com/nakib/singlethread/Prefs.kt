package com.nakib.singlethread

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("single_thread", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("enabled", v).commit()

    /**
     * Liveness heartbeat written by the guard service every few
     * seconds while it actually runs. The UI must never trust the
     * [enabled] flag alone: ColorOS can kill the process on recents
     * clear while the flag stays true, and showing "Guard is ON"
     * then is a lie. A fresh heartbeat (or the in-process alive flag)
     * is the only proof the guard is really running. commit() so the
     * value survives an abrupt process kill.
     */
    fun heartbeat(ctx: Context): Long = prefs(ctx).getLong("heartbeat", 0L)
    fun setHeartbeat(ctx: Context, v: Long) =
        prefs(ctx).edit().putLong("heartbeat", v).commit()

    /** Last known Always-on VPN state, reported by the service itself. */
    fun alwaysOn(ctx: Context): Boolean =
        prefs(ctx).getBoolean("always_on", false)
    fun setAlwaysOn(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("always_on", v).apply()

    /**
     * Auto-start state cannot be read through any Android API
     * (ColorOS keeps it private). Instead of showing a false
     * warning forever, remember when the user has opened the
     * Auto-start page from here and confirmed it.
     */
    fun autoStartConfirmed(ctx: Context): Boolean =
        prefs(ctx).getBoolean("autostart_confirmed", false)
    fun setAutoStartConfirmed(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("autostart_confirmed", v).apply()

    fun whitelist(ctx: Context): Set<String> =
        prefs(ctx).getStringSet("whitelist", emptySet()) ?: emptySet()

    fun setWhitelisted(ctx: Context, pkg: String, on: Boolean) {
        val cur = whitelist(ctx).toMutableSet()
        if (on) cur.add(pkg) else cur.remove(pkg)
        prefs(ctx).edit().putStringSet("whitelist", cur).commit()
    }

    /**
     * Consecutive failed background revive attempts, so a revive
     * path that keeps being blocked (e.g. FGS start not allowed)
     * retries a bounded number of times instead of waking the
     * phone forever. Reset on every successful service start.
     */
    fun reviveAttempts(ctx: Context): Int =
        prefs(ctx).getInt("revive_attempts", 0)
    fun setReviveAttempts(ctx: Context, v: Int) =
        prefs(ctx).edit().putInt("revive_attempts", v).commit()

    /**
     * Auto-update check (GitHub Releases, at most once a day).
     * On by default; when off, the app makes no update requests.
     */
    fun updateCheckOn(ctx: Context): Boolean =
        prefs(ctx).getBoolean("update_check_on", true)
    fun setUpdateCheckOn(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("update_check_on", v).apply()

    /** Newer version known to exist, cached for the in-app popup. */
    fun updateAvailable(ctx: Context): String? =
        prefs(ctx).getString("update_available_version", null)
    fun setUpdateAvailable(ctx: Context, v: String?) {
        val e = prefs(ctx).edit()
        if (v == null) e.remove("update_available_version")
        else e.putString("update_available_version", v)
        e.apply()
    }

    /**
     * Popup dismissed with "Later": do not nag again for the same
     * version within 24 h. A newer version always shows.
     */
    fun updateDismissedVersion(ctx: Context): String? =
        prefs(ctx).getString("update_dismissed_version", null)
    fun updateDismissedAt(ctx: Context): Long =
        prefs(ctx).getLong("update_dismissed_at", 0L)
    fun setUpdateDismissed(ctx: Context, version: String) =
        prefs(ctx).edit()
            .putString("update_dismissed_version", version)
            .putLong("update_dismissed_at", System.currentTimeMillis())
            .apply()

    /**
     * Set (commit, so it survives the process death an update
     * causes) when the user starts an update from the in-app
     * popup while inside the app. On MY_PACKAGE_REPLACED the new
     * version relaunches the app so the user lands back inside
     * instead of being thrown out. Notification/background
     * updates never set this, so they never force the app open.
     * Timestamped: a stale flag (>10 min) is ignored.
     */
    fun updateRelaunchAt(ctx: Context): Long =
        prefs(ctx).getLong("update_relaunch_at", 0L)
    fun setUpdateRelaunch(ctx: Context, on: Boolean) {
        val e = prefs(ctx).edit()
        if (on) e.putLong("update_relaunch_at", System.currentTimeMillis())
        else e.remove("update_relaunch_at")
        e.commit()
    }

    fun bangla(ctx: Context): Boolean = prefs(ctx).getBoolean("bangla", true)
    fun setBangla(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("bangla", v).apply()
}
