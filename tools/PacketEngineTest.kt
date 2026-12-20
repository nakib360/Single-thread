package com.nakib.singlethread

// Host-JVM tests for PacketEngine (not shipped in the APK).
// Run: kotlinc PacketEngine.kt tools/PacketEngineTest.kt -include-runtime -d /tmp/pet.jar && java -jar /tmp/pet.jar

private fun check(cond: Boolean, msg: String) {
    if (!cond) throw AssertionError("FAIL: $msg")
    println("ok - $msg")
}

private fun ip4(proto: Int, src: IntArray, dst: IntArray, payload: ByteArray): ByteArray {
    val out = ByteArray(20 + payload.size)
    out[0] = 0x45
    PacketEngine.put16(out, 2, out.size)
    out[8] = 64
    out[9] = proto.toByte()
    for (i in 0..3) { out[12 + i] = src[i].toByte(); out[16 + i] = dst[i].toByte() }
    PacketEngine.put16(out, 10, PacketEngine.checksum(out, 0, 20))
    System.arraycopy(payload, 0, out, 20, payload.size)
    return out
}

private fun udp(srcPort: Int, dstPort: Int, payload: ByteArray): ByteArray {
    val out = ByteArray(8 + payload.size)
    PacketEngine.put16(out, 0, srcPort)
    PacketEngine.put16(out, 2, dstPort)
    PacketEngine.put16(out, 4, out.size)
    System.arraycopy(payload, 0, out, 8, payload.size)
    return out
}

private fun tcp(srcPort: Int, dstPort: Int, seq: Long, ack: Long, flags: Int, payload: ByteArray): ByteArray {
    val out = ByteArray(20 + payload.size)
    PacketEngine.put16(out, 0, srcPort)
    PacketEngine.put16(out, 2, dstPort)
    PacketEngine.put32(out, 4, seq)
    PacketEngine.put32(out, 8, ack)
    out[12] = (5 shl 4).toByte()
    out[13] = flags.toByte()
    PacketEngine.put16(out, 14, 65535)
    System.arraycopy(payload, 0, out, 20, payload.size)
    return out
}

fun main() {
    val app = intArrayOf(10, 111, 0, 2)
    val dns = intArrayOf(94, 140, 14, 14)
    val web = intArrayOf(142, 250, 0, 1)

    // UDP DNS query -> forwarded, never blocked (53 and 853).
    for (port in intArrayOf(53, 853)) {
        val pkt = ip4(17, app, dns, udp(53000, port, byteArrayOf(1, 2, 3, 4)))
        val p = PacketEngine.parse(pkt, pkt.size)!!
        check(PacketEngine.classify(p) == PacketEngine.Kind.DNS_UDP, "UDP/$port is DNS_UDP")
        check(p.payload.contentEquals(byteArrayOf(1, 2, 3, 4)), "UDP/$port payload intact")
        val reply = PacketEngine.udpReply(p, byteArrayOf(9, 9))
        val r = PacketEngine.parse(reply, reply.size)!!
        check(r.src.contentEquals(p.dst) && r.dst.contentEquals(p.src), "UDP reply addresses swapped")
        check(r.srcPort == port && r.dstPort == 53000, "UDP reply ports swapped")
        check(r.payload.contentEquals(byteArrayOf(9, 9)), "UDP reply payload")
        // checksum verifies to zero over pseudo-header + segment
        val seg = reply.copyOfRange(20, reply.size)
        check(PacketEngine.pseudoChecksum(r.src, r.dst, 17, seg) == 0, "UDP reply checksum valid")
        check(PacketEngine.checksum(reply, 0, 20) == 0, "IPv4 header checksum valid")
    }

    // TCP DNS (DoT 853 / plain 53) -> forwarded.
    for (port in intArrayOf(53, 853)) {
        val pkt = ip4(6, app, dns, tcp(40000, port, 1000, 0, PacketEngine.FLAG_SYN, ByteArray(0)))
        val p = PacketEngine.parse(pkt, pkt.size)!!
        check(PacketEngine.classify(p) == PacketEngine.Kind.DNS_TCP, "TCP/$port is DNS_TCP")
    }

    // Blocked TCP SYN -> RST+ACK with ack = seq+1.
    run {
        val pkt = ip4(6, app, web, tcp(40001, 443, 5000, 0, PacketEngine.FLAG_SYN, ByteArray(0)))
        val p = PacketEngine.parse(pkt, pkt.size)!!
        check(PacketEngine.classify(p) == PacketEngine.Kind.TCP_RST, "TCP/443 SYN is TCP_RST")
        val rst = PacketEngine.tcpRst(p)
        val r = PacketEngine.parse(rst, rst.size)!!
        check(r.isRst && r.isAck, "RST flags")
        check(r.tcpAck == 5001L, "RST ack = seq+1")
        check(r.srcPort == 443 && r.dstPort == 40001, "RST ports swapped")
        val seg = rst.copyOfRange(20, rst.size)
        check(PacketEngine.pseudoChecksum(r.src, r.dst, 6, seg) == 0, "RST checksum valid")
    }

    // Blocked TCP data with ACK -> RST with seq = their ack.
    run {
        val pkt = ip4(6, app, web, tcp(40001, 443, 5001, 9000,
            PacketEngine.FLAG_ACK or PacketEngine.FLAG_PSH, byteArrayOf(1, 2, 3)))
        val p = PacketEngine.parse(pkt, pkt.size)!!
        val r = PacketEngine.parse(PacketEngine.tcpRst(p), 40)!!
        check(r.isRst && !r.isAck && r.tcpSeq == 9000L, "RST seq = incoming ack")
    }

    // Blocked UDP (QUIC 443) -> ICMP port unreachable quoting the packet.
    run {
        val pkt = ip4(17, app, web, udp(50000, 443, byteArrayOf(7, 7, 7)))
        val p = PacketEngine.parse(pkt, pkt.size)!!
        check(PacketEngine.classify(p) == PacketEngine.Kind.UDP_ICMP, "UDP/443 is UDP_ICMP")
        val icmp = PacketEngine.icmpUnreachable(p)
        check(icmp[20].toInt() == 3 && icmp[21].toInt() == 3, "ICMP type3 code3")
        check(PacketEngine.checksum(icmp, 20, icmp.size - 20) == 0, "ICMP checksum valid")
        val r = PacketEngine.parse(icmp, icmp.size)!!
        check(r.protocol == 1 && r.src.contentEquals(p.dst), "ICMP src is original dst")
    }

    // IPv6 UDP DNS + reply checksum.
    run {
        val payload = udp(53001, 53, byteArrayOf(5, 6))
        val pkt = ByteArray(40 + payload.size)
        pkt[0] = 0x60
        PacketEngine.put16(pkt, 4, payload.size)
        pkt[6] = 17; pkt[7] = 64
        pkt[8] = 0xFD.toByte(); pkt[23] = 2          // src fd00::2-ish
        pkt[24] = 0x26; pkt[25] = 0x06; pkt[39] = 0x11 // dst 2606:...:11
        System.arraycopy(payload, 0, pkt, 40, payload.size)
        val p = PacketEngine.parse(pkt, pkt.size)!!
        check(p.version == 6 && PacketEngine.classify(p) == PacketEngine.Kind.DNS_UDP, "IPv6 UDP/53 DNS")
        val reply = PacketEngine.udpReply(p, byteArrayOf(8))
        val r = PacketEngine.parse(reply, reply.size)!!
        val seg = reply.copyOfRange(40, reply.size)
        check(PacketEngine.pseudoChecksum(r.src, r.dst, 17, seg) == 0, "IPv6 UDP checksum valid")
        val icmp6 = PacketEngine.icmpUnreachable(
            PacketEngine.parse(
                pkt.copyOf().also { PacketEngine.put16(it, 42, 443) }, pkt.size)!!)
        check(icmp6[40].toInt() == 1 && icmp6[41].toInt() == 4, "ICMPv6 type1 code4")
        val seg6 = icmp6.copyOfRange(40, icmp6.size)
        val src6 = icmp6.copyOfRange(8, 24); val dst6 = icmp6.copyOfRange(24, 40)
        check(PacketEngine.pseudoChecksum(src6, dst6, 58, seg6) == 0, "ICMPv6 checksum valid")
    }

    // Malformed / fragmented / other protocols dropped safely.
    check(PacketEngine.parse(ByteArray(10), 10) == null, "short packet rejected")
    run {
        val pkt = ip4(17, app, web, udp(1, 443, ByteArray(0)))
        PacketEngine.put16(pkt, 6, 0x2000) // MF fragment flag
        check(PacketEngine.parse(pkt, pkt.size) == null, "fragment rejected")
        val icmpPkt = ip4(1, app, web, ByteArray(8))
        val p = PacketEngine.parse(icmpPkt, icmpPkt.size)!!
        check(PacketEngine.classify(p) == PacketEngine.Kind.DROP, "ICMP dropped")
    }

    // TCP reorder buffer: out-of-order, retransmit, overlap, wrap.
    run {
        val b = PacketEngine.TcpReorderBuffer(1001)
        check(b.offer(1006, byteArrayOf(6, 7, 8))!!.isEmpty(), "ooo segment held")
        check(b.expected == 1001L, "ack stays at gap")
        val out = b.offer(1001, byteArrayOf(1, 2, 3, 4, 5))!!
        check(out.contentEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)), "gap fill drains held")
        check(b.expected == 1009L, "ack advances past held")
        check(b.offer(1001, byteArrayOf(1, 2, 3))!!.isEmpty(), "pure retransmit dropped")
        val partial = b.offer(1007, byteArrayOf(7, 8, 9, 10))!!
        check(partial.contentEquals(byteArrayOf(9, 10)), "overlap trimmed")
        val wrap = PacketEngine.TcpReorderBuffer(0xFFFFFFFEL)
        val w = wrap.offer(0xFFFFFFFEL, byteArrayOf(1, 2, 3, 4))!!
        check(w.size == 4 && wrap.expected == 2L, "sequence wrap")
        val small = PacketEngine.TcpReorderBuffer(100, maxBuffered = 4)
        check(small.offer(200, ByteArray(8)) == null, "buffer bound resets")
        // Malformed variants rejected, never crash.
        check(PacketEngine.parse(ByteArray(60) { 0xFF.toByte() }, 60) == null, "garbage rejected")
        val trunc = ip4(6, app, dns, tcp(1, 53, 1, 0, PacketEngine.FLAG_SYN, ByteArray(0)))
        check(PacketEngine.parse(trunc, 30) == null, "truncated TCP rejected")
        val badUdp = ip4(17, app, dns, udp(1, 53, byteArrayOf(1)))
        PacketEngine.put16(badUdp, 24, 9999) // UDP length beyond packet
        check(PacketEngine.parse(badUdp, badUdp.size) == null, "bad UDP length rejected")
    }

    // TUN rebuild while a TCP DNS response is pending (1.1.7
    // regression): the connection was opened on session 1, the TUN
    // is rebuilt (foreground switch), and the upstream response
    // arrives BEFORE any further client packet. The reply must go
    // to the new session, not be discarded as stale.
    run {
        val router = PacketEngine.TunRouter()
        val session1 = ArrayList<ByteArray>()
        val session2 = ArrayList<ByteArray>()
        router.install { session1.add(it) }
        // SYN-ACK on the original session.
        val syn = PacketEngine.parse(
            ip4(6, app, dns, tcp(40002, 53, 7000, 0, PacketEngine.FLAG_SYN, ByteArray(0))), 40)!!
        val synAck = PacketEngine.tcpSegment(syn, 9001, 7001,
            PacketEngine.FLAG_SYN or PacketEngine.FLAG_ACK, ByteArray(0))
        check(router.write(synAck), "SYN-ACK written on session 1")
        val synAckP = PacketEngine.parse(synAck, synAck.size)!!
        check(synAckP.isSyn && synAckP.isAck, "handshake SYN-ACK flags")
        check(synAckP.tcpSeq == 9001L && synAckP.tcpAck == 7001L, "handshake seq/ack")
        // TUN rebuild; upstream response arrives with no client
        // packet in between to refresh any captured reference.
        router.install { session2.add(it) }
        val response = PacketEngine.tcpSegment(syn, 9002, 7001,
            PacketEngine.FLAG_PSH or PacketEngine.FLAG_ACK, byteArrayOf(1, 2, 3))
        check(router.write(response), "pending response written after rebuild")
        check(session1.size == 1, "nothing written to retired session")
        check(session2.size == 1 && session2[0].contentEquals(response),
            "response delivered to current session")
        // FIN after another rebuild still lands on the live session.
        val session3 = ArrayList<ByteArray>()
        router.install { session3.add(it) }
        val fin = PacketEngine.tcpSegment(syn, 9005, 7001,
            PacketEngine.FLAG_FIN or PacketEngine.FLAG_ACK, ByteArray(0))
        check(router.write(fin), "FIN written after second rebuild")
        val finP = PacketEngine.parse(session3[0], session3[0].size)!!
        check(finP.isFin && finP.isAck, "FIN flags intact")
        // Guard off: no session, writes dropped, nothing delivered.
        router.retireCurrent()
        check(!router.write(response), "write after retire returns false")
        check(session3.size == 1, "nothing delivered after retire")
    }

    // Writer blocked on the old session while a rebuild happens:
    // it must retry onto the new session, not write into the
    // retired one and not lose the packet.
    run {
        val router = PacketEngine.TunRouter()
        val session1 = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        val session2 = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        val sinkEntered = java.util.concurrent.CountDownLatch(1)
        val releaseSink = java.util.concurrent.CountDownLatch(1)
        router.install {
            sinkEntered.countDown()
            releaseSink.await(5, java.util.concurrent.TimeUnit.SECONDS)
            session1.add(it)
        }
        val first = Thread { router.write(byteArrayOf(1)) }
        first.start()
        sinkEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)
        val second = Thread { router.write(byteArrayOf(2)) }
        second.start()
        Thread.sleep(200) // second writer queues on session 1
        val installer = Thread { router.install { session2.add(it) } }
        installer.start()
        Thread.sleep(200)
        releaseSink.countDown()
        first.join(5000); second.join(5000); installer.join(5000)
        check(session1.size == 1, "only in-flight packet on retired session")
        check(session2.size == 1 && session2[0][0].toInt() == 2,
            "queued writer retried onto new session")
    }

    // Concurrent rebuilds + reader-thread writes: every write the
    // router accepts is delivered exactly once (no duplicates).
    run {
        val router = PacketEngine.TunRouter()
        val delivered = java.util.concurrent.atomic.AtomicInteger(0)
        val accepted = java.util.concurrent.atomic.AtomicInteger(0)
        router.install { delivered.incrementAndGet() }
        val writers = (1..4).map {
            Thread {
                repeat(500) {
                    if (router.write(byteArrayOf(1))) accepted.incrementAndGet()
                }
            }
        }
        writers.forEach { it.start() }
        repeat(50) { router.install { delivered.incrementAndGet() } }
        writers.forEach { it.join() }
        check(delivered.get() == accepted.get(),
            "concurrent writes delivered exactly once (${delivered.get()}/${accepted.get()})")
        check(accepted.get() > 1500, "most concurrent writes accepted")
    }


    // Foreground state machine (1.1.8 field bug): Home produces ONE
    // launcher resumed event; the old code required two distinct
    // launcher events, so the previous app stayed online on the
    // home screen forever, and Quickstep (recents) showed online.
    run {
        val t = ForegroundTracker()
        // WhatsApp in front.
        t.onEvent(ForegroundTracker.Surface.APP, "com.whatsapp", 10_000)
        t.evaluate(10_500)
        check(t.foreground == "com.whatsapp", "app resumed is foreground")
        // Home pressed: one launcher event. Within grace the app
        // is still shown (switching through launcher), after the
        // grace nobody is foreground even with no further events.
        t.onEvent(ForegroundTracker.Surface.HOME, "com.oppo.launcher", 11_000)
        t.evaluate(11_500)
        check(t.foreground == "com.whatsapp", "home grace keeps previous app briefly")
        t.evaluate(12_100)
        check(t.foreground == null, "single home event clears foreground after grace")
        // Overlap replay of the same events must not resurrect it.
        t.onEvent(ForegroundTracker.Surface.APP, "com.whatsapp", 10_000)
        t.onEvent(ForegroundTracker.Surface.HOME, "com.oppo.launcher", 11_000)
        t.evaluate(13_000)
        check(t.foreground == null, "replayed overlap events do not resurrect app")
    }
    run {
        // Recents (Quickstep): never foreground, previous app
        // clears after grace; picking an app cancels the clear.
        val t = ForegroundTracker()
        t.onEvent(ForegroundTracker.Surface.APP, "com.whatsapp", 0)
        t.onEvent(ForegroundTracker.Surface.HOME, "com.android.quickstep", 2_000)
        t.evaluate(2_500)
        check(t.foreground == "com.whatsapp", "quickstep never becomes foreground")
        t.onEvent(ForegroundTracker.Surface.APP, "com.android.chrome", 2_800)
        t.evaluate(5_000)
        check(t.foreground == "com.android.chrome", "app picked from recents cancels home clear")
        // Back to recents and stay there: nobody online.
        t.onEvent(ForegroundTracker.Surface.HOME, "com.android.quickstep", 6_000)
        t.evaluate(7_200)
        check(t.foreground == null, "staying in recents clears foreground")
    }
    run {
        // App switch is immediate; transient dialog and screen
        // off behave as before.
        val t = ForegroundTracker()
        t.onEvent(ForegroundTracker.Surface.APP, "com.whatsapp", 0)
        t.onEvent(ForegroundTracker.Surface.APP, "org.telegram.messenger", 1_000)
        t.evaluate(1_100)
        check(t.foreground == "org.telegram.messenger", "app switch immediate")
        t.onEvent(ForegroundTracker.Surface.TRANSIENT,
            "com.android.permissioncontroller", 2_000)
        t.evaluate(3_000)
        check(t.foreground == "org.telegram.messenger", "transient dialog keeps foreground")
        t.onEvent(ForegroundTracker.Surface.SCREEN_OFF, null, 4_000)
        t.evaluate(4_100)
        check(t.foreground == null, "screen off clears foreground")
        // Seed fallback only when no events were ever seen.
        val t2 = ForegroundTracker()
        t2.seed("com.whatsapp")
        check(t2.foreground == "com.whatsapp", "seed applies with no events")
        val t3 = ForegroundTracker()
        t3.onEvent(ForegroundTracker.Surface.HOME, "com.oppo.launcher", 0)
        t3.evaluate(2_000)
        t3.seed("com.whatsapp")
        check(t3.foreground == null, "seed does not override home state")
    }
    run {
        // Home-surface recognition (1.1.9): recents/launcher must
        // never be shown by name anywhere — notification or
        // whitelist list — whatever package/label it hides under.
        check(ForegroundTracker.isHomeSurface("com.android.quickstep"),
            "known recents package is home surface")
        check(ForegroundTracker.isHomeSurface("com.coloros.recents", "Quickstep"),
            "recents label is home surface")
        check(ForegroundTracker.isHomeSurface("com.example.quickstep.ui"),
            "quickstep in package name is home surface")
        check(ForegroundTracker.isHomeSurface("com.oppo.launcher"),
            "known launcher is home surface")
        check(ForegroundTracker.isHomeSurface("com.example.launcher"),
            "launcher suffix is home surface")
        check(!ForegroundTracker.isHomeSurface("com.whatsapp", "WhatsApp"),
            "regular app is not home surface")
        check(!ForegroundTracker.isHomeSurface("com.android.chrome", "Chrome"),
            "browser is not home surface")
    }

    run {
        // Switch window (1.1.20 race fix): fast polls only around
        // a switch, blocked-attempt triggers throttled so
        // background retry spam cannot keep fast polling alive.
        val w = SwitchWindow()
        check(!w.isFast(10_000), "steady state is not fast")
        w.onSwitch(10_000)
        check(w.isFast(10_100), "switch opens fast window")
        check(w.isFast(12_999), "fast window lasts 3 s")
        check(!w.isFast(13_000), "fast window expires")
        // Overlap replay of an old home event must not reopen it.
        w.onSwitch(10_000)
        check(!w.isFast(13_100), "replayed old switch event does not extend")
        // Blocked attempt triggers an immediate recheck + window.
        check(w.onBlockedAttempt(20_000), "blocked attempt triggers recheck")
        check(w.isFast(21_400), "attempt opens 1.5 s fast window")
        check(!w.onBlockedAttempt(20_500), "attempt trigger throttled")
        check(!w.onBlockedAttempt(22_900), "still throttled at 2.9 s")
        check(w.onBlockedAttempt(23_000), "trigger allowed after 3 s throttle")
        check(!w.isFast(24_600), "attempt window expires, steady state back")
    }

    println("ALL PACKET ENGINE TESTS PASSED")
}
