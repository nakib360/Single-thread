package com.nakib.singlethread

import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Release update check + update flow (same system as
 * HalkaBoard, plus an in-app popup).
 *
 * Check: app-open or once-a-day inexact alarm, at most once per
 * 24 h, tiny background thread. The guard/VPN path never touches
 * this; checking cannot affect blocking or realtime switching.
 *
 * Two ways to update, both ending at the system installer:
 *  1. Notification: tapping "update available" does NOT open the
 *     app. [UpdateDownloadService] downloads in the background and
 *     shows progress in the same notification, then launches the
 *     installer. If Android blocks that background launch, the
 *     notification becomes "tap to install".
 *  2. In-app popup (advanced): when an update is known, opening
 *     the app shows a centred popup. "Update now" downloads with
 *     progress inside the popup itself (and mirrored in the
 *     notification), then opens the installer.
 *
 * All popup/notification/toast text is English, whatever the
 * in-app language toggle says.
 *
 * Privacy: the only network traffic is the release check and,
 * after the user taps, the APK download. Nothing else is sent.
 * Turn it off in the Updates card and no check ever runs.
 */
object UpdateCheck {

    private const val REPO = "nakib360/Single-thread"
    private const val LATEST_URL =
        "https://github.com/$REPO/releases/latest"
    private const val KEY_LAST_CHECK = "update_last_check_ms"
    private const val KEY_NOTIFIED = "update_notified_version"
    private const val KEY_NOTIF_ASKED = "update_notif_permission_asked"
    const val CHANNEL_ID = "updates"
    const val NOTIFICATION_ID = 1200
    private const val DAY_MS = 24L * 60 * 60 * 1000

    const val ACTION_DOWNLOAD = "com.nakib.singlethread.UPDATE_DOWNLOAD"
    const val ACTION_INSTALL_STATUS =
        "com.nakib.singlethread.INSTALL_STATUS"
    const val EXTRA_VERSION = "version"

    internal const val MIN_APK_BYTES = 50_000L
    internal const val MAX_APK_BYTES = 20_000_000L

    /** "v1.3.0" / "1.3" -> [1,3,0]; null if not a plain version. */
    fun parseVersion(raw: String?): IntArray? {
        val s = raw?.trim()?.removePrefix("v")?.removePrefix("V")
            ?: return null
        if (!s.matches(Regex("""\d+(\.\d+){0,3}"""))) return null
        val parts = s.split('.').map { it.toIntOrNull() ?: return null }
        return IntArray(3) { i -> parts.getOrElse(i) { 0 } }
    }

    fun isNewer(candidate: String?, current: String?): Boolean {
        val c = parseVersion(candidate) ?: return false
        val cur = parseVersion(current) ?: return false
        for (i in 0 until 3) {
            if (c[i] != cur[i]) return c[i] > cur[i]
        }
        return false
    }

    fun apkUrl(version: String): String =
        "https://github.com/$REPO/releases/download/" +
            "v$version/SingleThread-$version.apk"

    fun currentVersionCode(context: Context): Long = try {
        val info = context.packageManager
            .getPackageInfo(context.packageName, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode
        else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: Exception) {
        0L
    }

    fun currentVersion(context: Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (_: Exception) {
        "0"
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("single_thread", Context.MODE_PRIVATE)

    /**
     * Check for an update (at most once per 24 h unless [force]).
     * [onUpdate] fires on the main thread when a newer version is
     * known — including instantly from cache, so the in-app popup
     * can appear the moment the app opens even inside the 24 h
     * window. [onResult] is a short English status for "Check now".
     */
    fun maybeCheck(
        context: Context,
        force: Boolean = false,
        onResult: ((String) -> Unit)? = null,
        onUpdate: ((String) -> Unit)? = null
    ) {
        val app = context.applicationContext
        if (!Prefs.updateCheckOn(app)) {
            onResult?.invoke("Update check is off")
            return
        }
        // Cached known update: popup immediately, no network needed.
        val cached = Prefs.updateAvailable(app)
        if (cached != null && isNewer(cached, currentVersion(app))) {
            onUpdate?.invoke(cached)
        } else if (cached != null) {
            Prefs.setUpdateAvailable(app, null)
        }
        val p = prefs(app)
        val now = System.currentTimeMillis()
        val last = try { p.getLong(KEY_LAST_CHECK, 0L) } catch (_: Exception) { 0L }
        if (!force && now - last < DAY_MS) return
        try { p.edit().putLong(KEY_LAST_CHECK, now).apply() } catch (_: Exception) {}
        Thread {
            val result = try { fetchLatestTag() } catch (_: Exception) { null }
            val main = Handler(Looper.getMainLooper())
            if (result == null) {
                if (onResult != null) main.post {
                    onResult("Update check failed. Check your connection.")
                }
                return@Thread
            }
            val version = result.removePrefix("v")
            if (isNewer(version, currentVersion(app))) {
                Prefs.setUpdateAvailable(app, version)
                val already = try {
                    p.getString(KEY_NOTIFIED, null)
                } catch (_: Exception) { null }
                if (force || already != version) {
                    notifyUpdate(app, version)
                    try {
                        p.edit().putString(KEY_NOTIFIED, version).apply()
                    } catch (_: Exception) {}
                }
                main.post {
                    onUpdate?.invoke(version)
                    onResult?.invoke("Update available: Single Thread $version")
                }
            } else {
                Prefs.setUpdateAvailable(app, null)
                if (onResult != null) {
                    main.post { onResult("You're up to date") }
                }
            }
        }.apply { isDaemon = true; name = "singlethread-update-check" }.start()
    }

    private fun fetchLatestTag(): String? {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(LATEST_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = 6000
                readTimeout = 6000
                setRequestProperty("User-Agent", "SingleThread")
            }
            val code = conn.responseCode
            if (code !in 300..399) return null
            val location = conn.getHeaderField("Location") ?: return null
            val tag = location.substringAfterLast("/tag/", "")
                .substringBefore('?').trim()
            return if (parseVersion(tag) != null) tag else null
        } finally {
            conn?.disconnect()
        }
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID, "Updates",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply { description = "Single Thread update notifications" }
            )
        } catch (_: Exception) { /* notifications unavailable */ }
    }

    fun builder(context: Context): Notification.Builder {
        ensureChannel(context)
        return if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(context)
        }
    }

    /** Broadcast PendingIntent that starts the download service. */
    fun downloadPendingIntent(
        context: Context, version: String
    ): PendingIntent {
        val intent = Intent(context, UpdateReceiver::class.java)
            .setAction(ACTION_DOWNLOAD)
            .putExtra(EXTRA_VERSION, version)
        return PendingIntent.getBroadcast(
            context, NOTIFICATION_ID, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun notifyUpdate(context: Context, version: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val notification = builder(context)
                .setSmallIcon(R.drawable.ic_stat_single_thread)
                .setContentTitle("Single Thread $version is available")
                .setContentText("Tap to download and update")
                .setContentIntent(downloadPendingIntent(context, version))
                .setAutoCancel(false)
                .build()
            nm.notify(NOTIFICATION_ID, notification)
        } catch (_: Exception) { /* permission missing: stay silent */ }
    }

    /** Download progress in the update notification. */
    fun notifyProgress(
        context: Context, version: String, pct: Int,
        label: String? = null
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val text = label ?: if (pct >= 0) {
                "Downloading… $pct%"
            } else {
                "Downloading…"
            }
            nm.notify(
                NOTIFICATION_ID,
                builder(context)
                    .setSmallIcon(R.drawable.ic_stat_single_thread)
                    .setContentTitle("Downloading Single Thread $version")
                    .setContentText(text)
                    .setProgress(100, pct.coerceAtLeast(0), pct < 0)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .build()
            )
        } catch (_: Exception) { /* progress is best-effort */ }
    }

    /** Simple English status notification on the same ID. */
    fun notifyStatus(
        context: Context,
        title: String,
        text: String,
        retryVersion: String? = null,
        autoCancel: Boolean = true
    ) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
                as NotificationManager
            val b = builder(context)
                .setSmallIcon(R.drawable.ic_stat_single_thread)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(autoCancel)
                .setOnlyAlertOnce(true)
            if (retryVersion != null) {
                b.setContentIntent(
                    downloadPendingIntent(context, retryVersion)
                )
            }
            nm.notify(NOTIFICATION_ID, b.build())
        } catch (_: Exception) { /* stay silent */ }
    }

    fun scheduleDaily(context: Context) {
        try {
            val app = context.applicationContext
            val am = app.getSystemService(Context.ALARM_SERVICE)
                as AlarmManager
            val pending = dailyPendingIntent(app)
            if (!Prefs.updateCheckOn(app)) {
                am.cancel(pending)
                return
            }
            am.setInexactRepeating(
                AlarmManager.RTC,
                System.currentTimeMillis() + DAY_MS,
                AlarmManager.INTERVAL_DAY,
                pending
            )
        } catch (_: Exception) { /* app-open check remains */ }
    }

    private fun dailyPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, UpdateReceiver::class.java)
            .setAction("com.nakib.singlethread.UPDATE_CHECK")
        return PendingIntent.getBroadcast(
            context, 1201, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    fun maybeRequestNotificationPermission(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return
        if (!Prefs.updateCheckOn(activity)) return
        val p = prefs(activity)
        val asked = try {
            p.getBoolean(KEY_NOTIF_ASKED, false)
        } catch (_: Exception) { false }
        if (asked) return
        try { p.edit().putBoolean(KEY_NOTIF_ASKED, true).apply() } catch (_: Exception) {}
        try {
            activity.requestPermissions(
                arrayOf("android.permission.POST_NOTIFICATIONS"), 1202
            )
        } catch (_: Exception) { /* permission UI unavailable */ }
    }

    /** Start the background download (no app UI). */
    fun startDownload(context: Context, version: String) {
        val intent = Intent(context, UpdateDownloadService::class.java)
            .putExtra(EXTRA_VERSION, version)
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        } catch (_: Exception) {
            notifyStatus(
                context,
                "Update could not start",
                "Tap to try again",
                retryVersion = version,
                autoCancel = false
            )
        }
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 ||
            context.packageManager.canRequestPackageInstalls()

    /**
     * Download + verify the release APK. Blocking: call off the
     * main thread. [onProgress] gets 0..100. Returns the verified
     * file, or null. Reuses an already-verified file. Partial
     * files are never installed.
     */
    fun downloadAndVerify(
        context: Context, version: String,
        onProgress: (Int) -> Unit
    ): File? {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val target = File(dir, "SingleThread-$version.apk")
        // Never keep APKs of other versions lying around: a stale
        // file must not be installable later by any path.
        dir.listFiles()?.forEach {
            if (it.name != target.name) it.delete()
        }
        if (target.exists() && verify(context, target, version)) {
            onProgress(100)
            return target
        }
        target.delete()
        val partial = File(dir, "SingleThread-$version.apk.part")
        partial.delete()
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(apkUrl(version)).openConnection()
                as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 30000
                setRequestProperty("User-Agent", "SingleThread")
            }
            if (conn.responseCode != 200) return null
            val expected = conn.contentLengthLong
            if (expected > MAX_APK_BYTES) return null
            var total = 0L
            var lastPct = -1
            var lastAt = 0L
            conn.inputStream.use { input ->
                partial.outputStream().use { out ->
                    val buf = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_APK_BYTES) return null
                        out.write(buf, 0, n)
                        if (expected > 0) {
                            val pct = (total * 100 / expected).toInt()
                            val now = System.currentTimeMillis()
                            if (pct != lastPct && now - lastAt >= 100) {
                                lastPct = pct
                                lastAt = now
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
            if (total < MIN_APK_BYTES) return null
            if (expected > 0 && total != expected) return null
            if (!verify(context, partial, version)) return null
            if (!partial.renameTo(target)) return null
            onProgress(100)
            return target
        } catch (_: Exception) {
            return null
        } finally {
            conn?.disconnect()
            partial.delete()
        }
    }

    private fun verify(context: Context, file: File, version: String): Boolean {
        return try {
            if (file.length() < MIN_APK_BYTES ||
                file.length() > MAX_APK_BYTES
            ) return false
            FileInputStream(file).use { fis ->
                if (fis.read() != 'P'.code || fis.read() != 'K'.code) {
                    return false
                }
            }
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(
                file.absolutePath, 0
            ) ?: return false
            // Strictly newer by BOTH name and code: a same/older
            // APK can never pass, whatever its filename claims.
            val archiveCode = if (Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION") info.versionCode.toLong()
            }
            info.packageName == context.packageName &&
                info.versionName == version &&
                isNewer(info.versionName, currentVersion(context)) &&
                archiveCode > currentVersionCode(context)
        } catch (_: Exception) {
            false
        }
    }

    /** Delete every cached update APK (old files never reuse). */
    fun clearCachedApks(context: Context) {
        try {
            File(context.cacheDir, "updates").listFiles()
                ?.forEach { it.delete() }
        } catch (_: Exception) { /* best effort */ }
    }

    /** Hand the verified APK to the system installer. */
    fun install(context: Context, file: File, version: String): Boolean {
        // Last-moment re-verification: if the installed version
        // has caught up (or passed) this file since download,
        // refuse. Downgrade/same-version install is impossible.
        if (!verify(context, file, version)) return false
        return try {
            val installer = context.packageManager.packageInstaller
            // Abandon any earlier staged sessions of ours so a
            // queued old confirmation can never install later.
            try {
                installer.mySessions.forEach { info ->
                    try { installer.abandonSession(info.sessionId) }
                    catch (_: Exception) {}
                }
            } catch (_: Exception) {}
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL
            ).apply { setAppPackageName(context.packageName) }
            val sessionId = installer.createSession(params)
            installer.openSession(sessionId).use { session ->
                session.openWrite("apk", 0, file.length()).use { out ->
                    FileInputStream(file).use { it.copyTo(out) }
                    session.fsync(out)
                }
                val statusIntent = Intent(context, UpdateReceiver::class.java)
                    .setAction(ACTION_INSTALL_STATUS)
                    .putExtra(EXTRA_VERSION, version)
                val pending = PendingIntent.getBroadcast(
                    context, sessionId, statusIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_MUTABLE
                )
                session.commit(pending.intentSender)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Daily alarm, boot, package-replaced, notification-tap download
 * start, and PackageInstaller status callbacks.
 */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            UpdateCheck.ACTION_DOWNLOAD -> {
                val version =
                    intent.getStringExtra(UpdateCheck.EXTRA_VERSION) ?: return
                UpdateCheck.startDownload(context, version)
            }
            UpdateCheck.ACTION_INSTALL_STATUS ->
                handleInstallStatus(context, intent)
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // Update installed: clear progress + cached update,
                // re-arm checks. (BootReceiver restarts the guard.)
                try {
                    val nm = context.getSystemService(
                        Context.NOTIFICATION_SERVICE
                    ) as NotificationManager
                    nm.cancel(UpdateCheck.NOTIFICATION_ID)
                } catch (_: Exception) {}
                Prefs.setUpdateAvailable(context, null)
                UpdateCheck.clearCachedApks(context)
                UpdateCheck.scheduleDaily(context)
                // If the update was started from the in-app popup
                // while the user was inside the app, bring them
                // back into the new version instead of leaving
                // them outside. Background/notification updates
                // never set this flag, so they never force the
                // app open. Stale flags (>10 min) are ignored.
                val relaunchAt = Prefs.updateRelaunchAt(context)
                if (relaunchAt > 0L) {
                    Prefs.setUpdateRelaunch(context, false)
                    if (System.currentTimeMillis() - relaunchAt <
                        10L * 60 * 1000
                    ) {
                        try {
                            context.startActivity(
                                Intent(context, MainActivity::class.java)
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    )
                            )
                        } catch (_: Exception) { /* best effort */ }
                    }
                }
            }
            else -> {
                UpdateCheck.scheduleDaily(context)
                UpdateCheck.maybeCheck(context)
            }
        }
    }

    private fun handleInstallStatus(context: Context, intent: Intent) {
        val version =
            intent.getStringExtra(UpdateCheck.EXTRA_VERSION) ?: ""
        val code = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE
        )
        when (code) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(
                    Intent.EXTRA_INTENT
                ) ?: return
                // Directly open the system installer. If Android
                // blocks this background launch (trampoline/BAL),
                // fall back to a tap-to-install notification whose
                // content intent goes straight to the installer.
                try {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(confirm)
                    UpdateCheck.notifyStatus(
                        context,
                        "Single Thread $version downloaded",
                        "Confirm the update to finish",
                        autoCancel = false
                    )
                } catch (_: Exception) {
                    try {
                        val nm = context.getSystemService(
                            Context.NOTIFICATION_SERVICE
                        ) as NotificationManager
                        val pending = PendingIntent.getActivity(
                            context, UpdateCheck.NOTIFICATION_ID + 2,
                            confirm,
                            PendingIntent.FLAG_UPDATE_CURRENT or
                                PendingIntent.FLAG_IMMUTABLE
                        )
                        val notification = UpdateCheck.builder(context)
                            .setSmallIcon(R.drawable.ic_stat_single_thread)
                            .setContentTitle(
                                "Single Thread $version downloaded"
                            )
                            .setContentText("Tap to install")
                            .setContentIntent(pending)
                            .setAutoCancel(true)
                            .build()
                        nm.notify(UpdateCheck.NOTIFICATION_ID, notification)
                    } catch (_: Exception) { /* stay silent */ }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Prefs.setUpdateAvailable(context, null)
                UpdateCheck.clearCachedApks(context)
                UpdateCheck.notifyStatus(
                    context, "Single Thread updated",
                    "Version $version is installed"
                )
            }
            else -> {
                // Cancelled or failed: no relaunch, tap retries
                // (verified APK is reused, so no re-download in
                // the common case).
                Prefs.setUpdateRelaunch(context, false)
                if (version.isNotEmpty()) {
                    UpdateCheck.notifyStatus(
                        context,
                        "Update was not installed",
                        "Tap to try again",
                        retryVersion = version,
                        autoCancel = false
                    )
                }
            }
        }
    }
}

/**
 * Background download with progress in the update notification.
 * The app UI never opens. One download at a time; a second tap
 * while downloading is ignored. Partial files are never installed.
 */
class UpdateDownloadService : Service() {

    companion object {
        @Volatile private var downloading = false
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?, flags: Int, startId: Int
    ): Int {
        val version =
            intent?.getStringExtra(UpdateCheck.EXTRA_VERSION) ?: ""
        // Must call startForeground promptly after
        // startForegroundService, even on early-exit paths.
        startForegroundCompat(progressNotification(version, -1))
        if (downloading) return START_NOT_STICKY
        if (UpdateCheck.parseVersion(version) == null ||
            !UpdateCheck.isNewer(version, UpdateCheck.currentVersion(this))
        ) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            UpdateCheck.notifyStatus(
                this, "You're up to date",
                "Single Thread ${UpdateCheck.currentVersion(this)} is installed"
            )
            stopSelf()
            return START_NOT_STICKY
        }
        if (!UpdateCheck.canInstall(this)) {
            // First-time permission needs a settings screen; offer it
            // from the notification instead of opening the app.
            stopForeground(STOP_FOREGROUND_REMOVE)
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                    as NotificationManager
                val act = Intent(this, UpdateActivity::class.java)
                    .putExtra(UpdateCheck.EXTRA_VERSION, version)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val pending = PendingIntent.getActivity(
                    this, UpdateCheck.NOTIFICATION_ID + 3, act,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_IMMUTABLE
                )
                nm.notify(
                    UpdateCheck.NOTIFICATION_ID,
                    UpdateCheck.builder(this)
                        .setSmallIcon(R.drawable.ic_stat_single_thread)
                        .setContentTitle("Install permission needed")
                        .setContentText("Tap to allow Single Thread updates")
                        .setContentIntent(pending)
                        .setAutoCancel(false)
                        .build()
                )
            } catch (_: Exception) { /* stay silent */ }
            stopSelf()
            return START_NOT_STICKY
        }
        downloading = true
        Thread {
            try {
                val file = UpdateCheck.downloadAndVerify(this, version) { pct ->
                    UpdateCheck.notifyProgress(this, version, pct)
                }
                if (file == null) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    UpdateCheck.notifyStatus(
                        this,
                        "Download failed",
                        "Check your connection. Tap to try again",
                        retryVersion = version,
                        autoCancel = false
                    )
                } else {
                    UpdateCheck.notifyProgress(
                        this, version, 100, "Opening installer…")
                    val ok = UpdateCheck.install(this, file, version)
                    stopForeground(STOP_FOREGROUND_DETACH)
                    if (!ok) {
                        UpdateCheck.notifyStatus(
                            this,
                            "Update failed",
                            "Could not start the installer. Tap to try again",
                            retryVersion = version,
                            autoCancel = false
                        )
                    }
                }
            } finally {
                downloading = false
                stopSelf()
            }
        }.apply { isDaemon = true; name = "singlethread-update-download" }.start()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        downloading = false
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(
                    UpdateCheck.NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
            } else {
                startForeground(UpdateCheck.NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(UpdateCheck.NOTIFICATION_ID, notification)
            } catch (_: Exception) { /* download still proceeds */ }
        }
    }

    private fun progressNotification(
        version: String, pct: Int, label: String? = null
    ): Notification {
        val text = label ?: if (pct >= 0) {
            "Downloading… $pct%"
        } else {
            "Downloading…"
        }
        return UpdateCheck.builder(this)
            .setSmallIcon(R.drawable.ic_stat_single_thread)
            .setContentTitle("Downloading Single Thread $version")
            .setContentText(text)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}

/**
 * Invisible trampoline used only when a screen is unavoidable:
 * first-time install-permission settings. After permission is
 * granted it starts the background download and finishes — no
 * download UI, no popup.
 */
class UpdateActivity : Activity() {

    private var version: String = ""
    private var awaitingPermission = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        version = intent?.getStringExtra(UpdateCheck.EXTRA_VERSION) ?: ""
        if (!UpdateCheck.canInstall(this)) {
            AlertDialog.Builder(this)
                .setTitle("Install permission needed")
                .setMessage(
                    "To update itself, Single Thread needs permission " +
                        "to install apps. You can turn this off again " +
                        "in Settings."
                )
                .setNegativeButton("Cancel") { _, _ -> finish() }
                .setPositiveButton("Open Settings") { _, _ ->
                    awaitingPermission = true
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(
                            this, "Could not open Settings",
                            Toast.LENGTH_SHORT
                        ).show()
                        finish()
                    }
                }
                .setOnCancelListener { finish() }
                .show()
        } else {
            UpdateCheck.startDownload(this, version)
            finish()
        }
    }

    override fun onResume() {
        super.onResume()
        if (awaitingPermission) {
            awaitingPermission = false
            if (UpdateCheck.canInstall(this)) {
                UpdateCheck.startDownload(this, version)
            }
            finish()
        }
    }
}
