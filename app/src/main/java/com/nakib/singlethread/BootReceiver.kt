package com.nakib.singlethread

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        // ACTION_RESURRECT is our own exact-alarm broadcast. Receiving
        // an exact alarm is an exempt foreground-service start on
        // Android 12+, which a bare getForegroundService PendingIntent
        // fired by an alarm is not reliably treated as on ColorOS.
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != "android.intent.action.QUICKBOOT_POWERON" &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            intent.action != ACTION_RESURRECT
        ) return
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            // Just updated: cancel any notification the previous
            // version posted (it can outlive the old process with
            // stale text) and always restart the guard so a fresh
            // notification is posted by the new code, even if a
            // service instance claims to be alive.
            ThreadVpnService.cancelStaleNotification(context)
            if (Prefs.enabled(context) &&
                VpnService.prepare(context) == null
            ) {
                runCatching { ThreadVpnService.start(context) }
            }
            GuardJobService.schedulePeriodic(context)
            return
        }
        if (!Prefs.enabled(context)) return
        if (ThreadVpnService.alive) return // already running: no redundant start
        // If VPN consent is still held (or Always-on VPN is set), we can
        // restart silently. Otherwise the user opens the app once.
        if (VpnService.prepare(context) == null) {
            runCatching { ThreadVpnService.start(context) }
        }
        GuardJobService.schedulePeriodic(context)
    }

    companion object {
        const val ACTION_RESURRECT = "com.nakib.singlethread.RESURRECT"
    }
}
