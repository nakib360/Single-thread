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
import android.graphics.Bitmap
import android.graphics.Canvas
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
    @Volatile private var running = false

    private var candidates: List<String> = emptyList()
    private var candidatesAt = 0L
    private var blockedNow: List<String>? = null
    private var foreground: String? = null
    private var launcherPkg: String? = null
    private var launcherStreak = 0
    private var eventWatermark = 0L
    private val usageEvent = UsageEvents.Event()
    private var usageAccessOk = true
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
        ThreadPoolExecutor.DiscardPolicy()
    )
    private val tcpDns = ConcurrentHashMap<String, TcpDnsConn>()
    @Volatile private var replyWindowStart = 0L
    @Volatile private var replyCount = 0

    private val poll = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { tick() }
            handler.postDelayed(this, POLL_MS)
        }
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
        Prefs.setEnabled(this, true)
        alive = true
        Prefs.setHeartbeat(this, System.currentTimeMillis())
        runCatching { Prefs.setAlwaysOn(this, isAlwaysOn) }
        scheduleWatchdog()
        GuardJobService.schedulePeriodic(this)
        startForegroundCompat(notification())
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
     * Watchdog: while the guard runs, keep an exact alarm ~5 min in
     * the future. AlarmManager lives in system_server, so it survives
     * the process being killed (even when onDestroy/onTaskRemoved
     * never run, e.g. OEM force-kill on "clear all"). When it fires
     * and the guard is still enabled, the service comes back; if it
     * was already running, onStartCommand just re-arms the watchdog.
     */
    private fun scheduleWatchdog() {
        val now = System.currentTimeMillis()
        if (now - watchdogAt < 60_000L) return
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
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        }
        closeTun()
        if (Prefs.enabled(this) && !intentionalStop) {
            scheduleRestart()
            GuardJobService.scheduleExpedited(this)
        }
        super.onDestroy()
    }

    private fun stopGuard() {
        intentionalStop = true
        alive = false
        Prefs.setHeartbeat(this, 0L)
        cancelAlarms()
        GuardJobService.cancelAll(this)
        running = false
        handler.removeCallbacks(poll)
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
        if (candidates.isEmpty() || now - candidatesAt > CANDIDATES_TTL_MS) {
            candidates = blockablePackages()
            candidatesAt = now
        }
        updateForeground(now)
        val blocked = RustCore.blocked(foreground, Prefs.whitelist(this), candidatesJoined())
        if (blocked != blockedNow || (tunDead && blocked.isNotEmpty())) {
            // Only remember the set when the TUN actually took it, so a
            // failed establish() (consent momentarily unavailable) is
            // retried next poll instead of silently never blocking.
            if (rebuild(blocked)) {
                tunDead = false
                blockedNow = blocked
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

    /** Names of apps currently allowed online — nothing else. */
    private fun allowedNamesText(): String {
        val bn = Prefs.bangla(this)
        if (!usageAccessOk) {
            return if (bn) "⚠ Usage access অনুমতি দাও — guard থেমে আছে"
            else "⚠ Grant Usage access — guard paused"
        }
        if (establishFailed) {
            return if (bn) "⚠ VPN অনুমতি দাও — guard থেমে আছে"
            else "⚠ Grant VPN permission — guard paused"
        }
        val names = LinkedHashSet<String>()
        foreground?.let { names.add(appLabel(it)) }
        for (pkg in Prefs.whitelist(this).sorted()) names.add(appLabel(pkg))
        if (names.isEmpty()) {
            return if (bn) "কেউ internet পাচ্ছে না" else "No app is online"
        }
        val joined = names.joinToString(", ")
        return if (bn) "internet পাচ্ছে: $joined" else "Online: $joined"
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
        val from = if (eventWatermark == 0L) now - SEED_WINDOW_MS
        else maxOf(eventWatermark - EVENT_OVERLAP_MS, now - SEED_WINDOW_MS)
        val events = runCatching { usm.queryEvents(from, now) }.getOrNull() ?: return
        val event = usageEvent
        var latest: String? = null
        var latestTime = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED &&
                event.timeStamp >= latestTime &&
                !isTransientPackage(event.packageName)
            ) {
                latest = event.packageName
                latestTime = event.timeStamp
            }
        }
        eventWatermark = now
        if (latest == null) return // no change: previous foreground stands
        if (launcherPkg == null) launcherPkg = resolveLauncher()
        if (latest == launcherPkg) {
            // Home screen: after a short grace (app switching passes
            // through the launcher), nobody gets internet.
            if (++launcherStreak >= 2) foreground = null
        } else {
            launcherStreak = 0
            foreground = latest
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

    private fun resolveLauncher(): String? {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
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
        launcherPkg?.let { exempt.add(it) }
        resolveLauncher()?.let { exempt.add(it) }
        runCatching {
            getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        }.getOrNull()?.let { exempt.add(it) }
        runCatching { Telephony.Sms.getDefaultSmsPackage(this) }
            .getOrNull()?.let { exempt.add(it) }

        return packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .filter { it.packageName !in exempt }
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
        startDrain(newTun)
        old?.let { runCatching { it.close() } }
        return true
    }

    // ------------------------------------------------------------ TUN I/O

    private fun startDrain(fd: ParcelFileDescriptor) {
        thread(isDaemon = true, name = "st-drain") {
            val input = FileInputStream(fd.fileDescriptor)
            val output = FileOutputStream(fd.fileDescriptor)
            val buf = ByteArray(32767)
            try {
                while (running && tun === fd) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    // Rust core parses, classifies and crafts any
                    // RST/ICMP reply; Kotlin only does socket I/O.
                    val p = PacketEngine.process(buf, n) ?: continue
                    when (p.kind) {
                        PacketEngine.Kind.DNS_UDP ->
                            dnsExecutor.execute { forwardUdpDns(p, output, fd) }
                        PacketEngine.Kind.DNS_TCP -> handleTcpDns(p, output, fd)
                        PacketEngine.Kind.TCP_RST, PacketEngine.Kind.UDP_ICMP ->
                            if (replyAllowed()) p.reply?.let { writeTun(output, fd, it) }
                        PacketEngine.Kind.DROP -> Unit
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

    /** Bound RST/ICMP replies so a spamming app cannot make us flood. */
    private fun replyAllowed(): Boolean {
        val now = System.currentTimeMillis()
        if (now - replyWindowStart >= 1000) {
            replyWindowStart = now
            replyCount = 0
        }
        return ++replyCount <= MAX_REPLIES_PER_SEC
    }

    private fun writeTun(output: FileOutputStream, fd: ParcelFileDescriptor, packet: ByteArray) {
        if (tun !== fd) return
        synchronized(output) {
            runCatching { output.write(packet) }
        }
    }

    /** Forward one UDP DNS query unchanged to the server the app chose. */
    private fun forwardUdpDns(p: PacketEngine.Parsed, output: FileOutputStream, fd: ParcelFileDescriptor) {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            if (!protect(socket)) return
            socket.soTimeout = DNS_TIMEOUT_MS
            val dst = InetAddress.getByAddress(p.dst)
            socket.connect(InetSocketAddress(dst, p.dstPort))
            socket.send(DatagramPacket(p.payload, p.payload.size))
            val buf = ByteArray(4096)
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            val payload = buf.copyOf(reply.length)
            writeTun(output, fd, PacketEngine.udpReply(p, payload))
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
        val template: PacketEngine.Parsed,
        val output: FileOutputStream,
        val fd: ParcelFileDescriptor,
        @Volatile var clientSeqNext: Long,
        @Volatile var serverSeqNext: Long
    ) {
        @Volatile var socket: Socket? = null
        @Volatile var closed = false
        val pending = ArrayList<ByteArray>()
        // Serializes upstream writes so DNS bytes can never reorder.
        val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "st-dns-w").apply { isDaemon = true }
        }
    }

    private fun handleTcpDns(p: PacketEngine.Parsed, output: FileOutputStream, fd: ParcelFileDescriptor) {
        val key = tcpKey(p)
        if (p.isRst) {
            tcpDns.remove(key)?.let { closeTcpDns(it) }
            return
        }
        if (p.isSyn && !p.isAck) {
            val existing = tcpDns[key]
            if (existing != null) {
                // SYN retransmit: resend SYN-ACK if already connected.
                if (existing.socket != null) {
                    writeTun(output, fd, PacketEngine.tcpSegment(
                        p, existing.serverSeqNext - 1, existing.clientSeqNext,
                        PacketEngine.FLAG_SYN or PacketEngine.FLAG_ACK, ByteArray(0)))
                }
                return
            }
            if (tcpDns.size >= MAX_TCP_DNS) {
                writeTun(output, fd, PacketEngine.tcpRst(p))
                return
            }
            val isn = (System.nanoTime() and 0x7FFFFFFFL)
            val conn = TcpDnsConn(p, output, fd,
                clientSeqNext = (p.tcpSeq + 1) and 0xFFFFFFFFL,
                serverSeqNext = (isn + 1) and 0xFFFFFFFFL)
            tcpDns[key] = conn
            dnsExecutor.execute { connectTcpDns(key, conn, isn) }
            return
        }
        val conn = tcpDns[key]
        if (conn == null) {
            if (replyAllowed()) writeTun(output, fd, PacketEngine.tcpRst(p))
            return
        }
        if (p.payload.isNotEmpty()) {
            // Trim retransmitted overlap; only new bytes go upstream.
            val start = p.tcpSeq
            val expected = conn.clientSeqNext
            val skip = seqDiff(expected, start) // bytes already seen
            if (skip < p.payload.size) {
                val fresh = if (skip > 0) p.payload.copyOfRange(skip, p.payload.size)
                else p.payload
                conn.clientSeqNext = (expected + fresh.size) and 0xFFFFFFFFL
                synchronized(conn) {
                    val s = conn.socket
                    if (s == null) conn.pending.add(fresh)
                    else conn.writer.execute {
                        runCatching { s.getOutputStream().write(fresh); s.getOutputStream().flush() }
                    }
                }
            }
            writeTun(output, fd, PacketEngine.tcpSegment(
                p, conn.serverSeqNext, conn.clientSeqNext,
                PacketEngine.FLAG_ACK, ByteArray(0)))
        }
        if (p.isFin) {
            conn.clientSeqNext = (conn.clientSeqNext + 1) and 0xFFFFFFFFL
            writeTun(output, fd, PacketEngine.tcpSegment(
                p, conn.serverSeqNext, conn.clientSeqNext,
                PacketEngine.FLAG_ACK, ByteArray(0)))
            runCatching { conn.socket?.shutdownOutput() }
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
        try {
            val socket = Socket()
            if (!protect(socket)) throw IllegalStateException("protect failed")
            socket.soTimeout = TCP_DNS_TIMEOUT_MS
            socket.tcpNoDelay = true
            socket.connect(
                InetSocketAddress(InetAddress.getByAddress(p.dst), p.dstPort),
                DNS_TIMEOUT_MS
            )
            synchronized(conn) {
                conn.socket = socket
                for (chunk in conn.pending) socket.getOutputStream().write(chunk)
                conn.pending.clear()
                socket.getOutputStream().flush()
            }
            writeTun(conn.output, conn.fd, PacketEngine.tcpSegment(
                p, isn, conn.clientSeqNext,
                PacketEngine.FLAG_SYN or PacketEngine.FLAG_ACK, ByteArray(0)))
            thread(isDaemon = true, name = "st-dns-tcp") {
                val buf = ByteArray(4096)
                try {
                    while (!conn.closed) {
                        val n = socket.getInputStream().read(buf)
                        if (n < 0) break
                        var off = 0
                        while (off < n) {
                            val len = minOf(1200, n - off)
                            val chunk = buf.copyOfRange(off, off + len)
                            writeTun(conn.output, conn.fd, PacketEngine.tcpSegment(
                                p, conn.serverSeqNext, conn.clientSeqNext,
                                PacketEngine.FLAG_PSH or PacketEngine.FLAG_ACK, chunk))
                            conn.serverSeqNext =
                                (conn.serverSeqNext + len) and 0xFFFFFFFFL
                            off += len
                        }
                    }
                } catch (e: Exception) {
                    // timeout / reset: close below
                } finally {
                    if (!conn.closed) {
                        writeTun(conn.output, conn.fd, PacketEngine.tcpSegment(
                            p, conn.serverSeqNext, conn.clientSeqNext,
                            PacketEngine.FLAG_FIN or PacketEngine.FLAG_ACK, ByteArray(0)))
                        conn.serverSeqNext =
                            (conn.serverSeqNext + 1) and 0xFFFFFFFFL
                    }
                    tcpDns.remove(key)
                    closeTcpDns(conn)
                }
            }
        } catch (e: Exception) {
            tcpDns.remove(key)
            writeTun(conn.output, conn.fd, PacketEngine.tcpRst(p))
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
            .setLargeIcon(logoBitmap())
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

    // Full-colour app logo for the notification large icon, rendered once
    // from the vector drawable and cached (128px, ~64 KB, freed with the
    // process). The small icon stays an alpha-mask silhouette because
    // Android renders it in a single colour.
    @Volatile private var cachedLogo: Bitmap? = null

    private fun logoBitmap(): Bitmap? {
        cachedLogo?.let { return it }
        return runCatching {
            val d = getDrawable(R.drawable.ic_logo_color) ?: return null
            val bmp = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            d.setBounds(0, 0, canvas.width, canvas.height)
            d.draw(canvas)
            cachedLogo = bmp
            bmp
        }.getOrNull()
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
        private const val POLL_MS = 1000L
        private const val SEED_WINDOW_MS = 300_000L
        private const val EVENT_OVERLAP_MS = 5_000L
        private const val CANDIDATES_TTL_MS = 300_000L
        private const val DNS_TIMEOUT_MS = 5_000
        private const val TCP_DNS_TIMEOUT_MS = 30_000
        private const val MAX_TCP_DNS = 32
        private const val MAX_REPLIES_PER_SEC = 200
        private const val RESTART_REQ = 42
        private const val WATCHDOG_REQ = 45
        private const val WATCHDOG_MS = 5 * 60_000L
        private const val HEARTBEAT_MS = 5_000L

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
