package com.nakib.singlethread

import android.app.Application
import android.net.VpnService

/**
 * Last line of defence: the user said the guard must stay ON
 * until they turn it off themselves. If any uncaught exception
 * ever kills this process while the guard is enabled, schedule
 * the resurrection paths (exact alarm + expedited job) BEFORE
 * handing over to the default handler, so the guard comes back
 * on its own instead of waiting for the user to open the app.
 * Bounded by the same revive-attempt counter as other paths, so
 * a crash loop cannot wake the phone forever; a successful
 * service start resets it.
 */
class GuardApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                if (Prefs.enabled(this) &&
                    VpnService.prepare(this) == null
                ) {
                    val attempts = Prefs.reviveAttempts(this) + 1
                    Prefs.setReviveAttempts(this, attempts)
                    if (attempts <= 10) {
                        BootReceiver.scheduleResurrectAlarm(this, 2_000L)
                        GuardJobService.scheduleExpedited(this)
                        GuardJobService.schedulePeriodic(this)
                    }
                }
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }
}
