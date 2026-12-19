package com.nakib.singlethread

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.VpnService
import android.os.Build

/**
 * Second resurrection path besides exact alarms.
 *
 * Why the 1.1.2 exact-alarm restart alone was not enough on
 * Realme/ColorOS: swiping the app from recents (or "clear all")
 * does not merely kill the process — ColorOS puts the package in a
 * stopped-like state, which cancels its alarms and blocks
 * background starts until the user opens the app again or the app
 * is whitelisted for auto-start / Always-on VPN. No alarm type
 * survives that. JobScheduler jobs are held by system_server and
 * are another independent path back in; combined with the
 * app-open revive and the Always-on/Auto-start setup, every door
 * Android and ColorOS leave open is covered.
 */
class GuardJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        if (Prefs.enabled(this) && !ThreadVpnService.alive &&
            VpnService.prepare(this) == null
        ) {
            // A job execution is not always an exempt FGS start on
            // Android 12+; if refused, tryStart falls back to a
            // bounded exact-alarm retry instead of giving up.
            BootReceiver.tryStart(this)
        }
        return false // work is synchronous; nothing to finish later
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_PERIODIC = 71
        private const val JOB_EXPEDITED = 72

        /** Periodic safety net while the guard is enabled. */
        fun schedulePeriodic(ctx: Context) {
            runCatching {
                val js = ctx.getSystemService(JobScheduler::class.java)
                    ?: return
                // Re-scheduling the same periodic job replaces it and
                // resets its 15-minute clock. This is called on every
                // service start / app open, which could postpone the
                // safety net indefinitely; keep the existing job.
                if (js.getPendingJob(JOB_PERIODIC) != null) return
                val info = JobInfo.Builder(
                    JOB_PERIODIC,
                    ComponentName(ctx, GuardJobService::class.java)
                )
                    .setPeriodic(15 * 60_000L) // platform minimum
                    .setPersisted(true) // survives reboot
                    .build()
                js.schedule(info)
            }
        }

        /** One-off expedited revive, e.g. right after task removal. */
        fun scheduleExpedited(ctx: Context) {
            runCatching {
                val js = ctx.getSystemService(JobScheduler::class.java)
                    ?: return
                val builder = JobInfo.Builder(
                    JOB_EXPEDITED,
                    ComponentName(ctx, GuardJobService::class.java)
                )
                if (Build.VERSION.SDK_INT >= 31) {
                    builder.setExpedited(true)
                } else {
                    builder.setMinimumLatency(2_000L)
                }
                js.schedule(builder.build())
            }
        }

        fun cancelAll(ctx: Context) {
            runCatching {
                val js = ctx.getSystemService(JobScheduler::class.java)
                    ?: return
                js.cancel(JOB_PERIODIC)
                js.cancel(JOB_EXPEDITED)
            }
        }
    }
}
