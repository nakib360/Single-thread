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

    println("ALL PACKET ENGINE TESTS PASSED")
}
