package com.nakib.singlethread

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences("single_thread", Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("enabled", v).apply()

    fun whitelist(ctx: Context): Set<String> =
        prefs(ctx).getStringSet("whitelist", emptySet()) ?: emptySet()

    fun setWhitelisted(ctx: Context, pkg: String, on: Boolean) {
        val cur = whitelist(ctx).toMutableSet()
        if (on) cur.add(pkg) else cur.remove(pkg)
        prefs(ctx).edit().putStringSet("whitelist", cur).apply()
    }

    fun bangla(ctx: Context): Boolean = prefs(ctx).getBoolean("bangla", true)
    fun setBangla(ctx: Context, v: Boolean) =
        prefs(ctx).edit().putBoolean("bangla", v).apply()
}
