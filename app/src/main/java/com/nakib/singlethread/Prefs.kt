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

    fun bangla(ctx: Context): Boolean = prefs(ctx).getBoolean("bangla", true)
    fun setBangla(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("bangla", v).apply()
}
