package com.nakib.singlethread

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build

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
                tryStart(context)
            }
            GuardJobService.schedulePeriodic(context)
            return
        }
        GuardJobService.schedulePeriodic(context)
        if (!Prefs.enabled(context)) return
        if (ThreadVpnService.alive) return // already running: no redundant start
        // If VPN consent is still held (or Always-on VPN is set), we can
        // restart silently. Otherwise the user opens the app once.
        if (VpnService.prepare(context) == null) {
            tryStart(context)
        }
    }

    companion object {
        const val ACTION_RESURRECT = "com.nakib.singlethread.RESURRECT"
        private const val RETRY_REQ = 46
        private const val MAX_REVIVE_ATTEMPTS = 10

        /**
         * Start the guard, and if the start itself is refused
         * (ForegroundServiceStartNotAllowedException on Android
         * 12+ when this path is not treated as exempt, OEM
         * background-start block, ...), do not silently give up
         * until the user opens the app: schedule another exact
         * resurrect alarm ~30 s out, bounded so a permanently
         * blocked start cannot wake the phone forever. A
         * successful start resets the counter.
         */
        fun tryStart(context: Context) {
            val ok = runCatching { ThreadVpnService.start(context) }.isSuccess
            if (ok) return
            val attempts = Prefs.reviveAttempts(context) + 1
            Prefs.setReviveAttempts(context, attempts)
            if (attempts > MAX_REVIVE_ATTEMPTS) return
            scheduleResurrectAlarm(context, 30_000L)
        }

        fun scheduleResurrectAlarm(context: Context, delayMs: Long) {
            runCatching {
                val am = context.getSystemService(AlarmManager::class.java)
                    ?: return
                val pending = PendingIntent.getBroadcast(
                    context, RETRY_REQ,
                    Intent(context, BootReceiver::class.java)
                        .setAction(ACTION_RESURRECT),
                    PendingIntent.FLAG_IMMUTABLE or
                        PendingIntent.FLAG_UPDATE_CURRENT
                )
                val at = System.currentTimeMillis() + delayMs
                if (Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()) {
                    am.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, at, pending)
                } else {
                    am.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP, at, pending)
                }
            }
        }
    }
}
