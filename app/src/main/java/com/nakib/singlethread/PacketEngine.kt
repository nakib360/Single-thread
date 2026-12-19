package com.nakib.singlethread

/**
 * Packet/DNS decisions come from the Rust core (process/udpReply/
 * tcpSegment delegate over JNI). The pure-Kotlin implementation below
 * is only a fallback if the native library fails to load, and doubles
 * as a host-JVM-testable reference (tools/PacketEngineTest.kt) whose
 * cases mirror the Rust packet_tests.
 *
 * Policy encoded here:
 *  - DNS is never blocked: UDP/TCP to port 53 or 853 (plain DNS and
 *    DNS-over-TLS) is classified for forwarding to the exact server
 *    the app chose, unchanged. System-resolver / Private DNS traffic
 *    never enters the TUN at all (system UIDs are never routed into
 *    the VPN), so the phone's DNS setting is untouched either way.
 *  - Other TCP gets a RST and other UDP an ICMP port-unreachable, so
 *    blocked apps fail fast instead of retrying into a sync storm.
 *  - Everything else is dropped silently.
 */
object PacketEngine {

    enum class Kind { DROP, TCP_RST, UDP_ICMP, DNS_UDP, DNS_TCP }

    class Parsed(
        val version: Int,               // 4 or 6
        val src: ByteArray,             // 4 or 16 bytes
        val dst: ByteArray,
        val protocol: Int,              // 6 TCP, 17 UDP
        val headerLen: Int,             // IP header length
        val totalLen: Int,
        val srcPort: Int,
        val dstPort: Int,
        val tcpSeq: Long,               // unsigned 32-bit, TCP only
        val tcpAck: Long,
        val tcpFlags: Int,
        val payload: ByteArray,         // transport payload (may be empty)
        val raw: ByteArray,             // copy of the whole IP packet
        val kind: Kind = Kind.DROP,
        val reply: ByteArray? = null    // pre-crafted RST/ICMP, if any
    ) {
        val isSyn get() = tcpFlags and 0x02 != 0
        val isAck get() = tcpFlags and 0x10 != 0
        val isFin get() = tcpFlags and 0x01 != 0
        val isRst get() = tcpFlags and 0x04 != 0
        val isPsh get() = tcpFlags and 0x08 != 0
    }

    /**
     * Client-to-server TCP byte-stream reassembly for the DNS proxy.
     * The old proxy treated every segment as contiguous: an
     * out-of-order segment (gap before it) was forwarded as if the
     * missing bytes had arrived, silently corrupting the DNS/DoT
     * stream. This buffer trims retransmitted overlap, holds
     * out-of-order bytes (bounded) until the gap fills, and only
     * releases bytes in sequence order. [expected] is the next
     * sequence number wanted, i.e. the ACK to send.
     */
    class TcpReorderBuffer(startSeq: Long, private val maxBuffered: Int = 64 * 1024) {
        var expected: Long = startSeq and 0xFFFFFFFFL
            private set
        private val held = ArrayList<Pair<Long, ByteArray>>() // seq -> bytes
        private var heldBytes = 0

        /** Signed distance a-b in 32-bit sequence space. */
        private fun diff(a: Long, b: Long): Int {
            var d = (a - b) and 0xFFFFFFFFL
            if (d >= 0x80000000L) d -= 0x100000000L
            return d.toInt()
        }

        /**
         * Offer one segment. Returns in-order bytes now deliverable
         * upstream (possibly empty). Returns null if the segment
         * would exceed the buffer bound — caller should reset.
         */
        fun offer(seq: Long, data: ByteArray): ByteArray? {
            if (data.isEmpty()) return ByteArray(0)
            var s = seq and 0xFFFFFFFFL
            var d = data
            val skip = diff(expected, s) // bytes already delivered
            if (skip >= d.size) return ByteArray(0) // pure retransmit
            if (skip > 0) {
                d = d.copyOfRange(skip, d.size)
                s = expected
            }
            if (s != expected) {
                // Gap: hold (dedupe against already-held ranges).
                if (heldBytes + d.size > maxBuffered) return null
                for ((hs, hd) in held) {
                    if (hs == s && hd.size >= d.size) return ByteArray(0)
                }
                held.add(s to d)
                heldBytes += d.size
                return ByteArray(0)
            }
            val out = ArrayList<ByteArray>()
            out.add(d)
            expected = (expected + d.size) and 0xFFFFFFFFL
            // Drain held segments that now connect (trimming overlap).
            var progressed = true
            while (progressed) {
                progressed = false
                val it = held.iterator()
                while (it.hasNext()) {
                    val (hs, hd) = it.next()
                    val over = diff(expected, hs)
                    if (over >= hd.size) {
                        it.remove(); heldBytes -= hd.size; progressed = true
                    } else if (over >= 0) {
                        val fresh = if (over > 0) hd.copyOfRange(over, hd.size) else hd
                        out.add(fresh)
                        expected = (expected + fresh.size) and 0xFFFFFFFFL
                        it.remove(); heldBytes -= hd.size; progressed = true
                    }
                }
            }
            if (out.size == 1) return out[0]
            val total = out.sumOf { it.size }
            val joined = ByteArray(total)
            var at = 0
            for (c in out) { System.arraycopy(c, 0, joined, at, c.size); at += c.size }
            return joined
        }
    }

    /**
     * Routes reply packets to the CURRENT TUN session.
     *
     * Bug this fixes (1.1.7): each TcpDnsConn captured the TUN
     * output/fd at SYN time and only refreshed it when another
     * client packet arrived. After a TUN rebuild (foreground
     * switch), an upstream TCP DNS response arriving before any
     * further client packet was written to the stale fd and
     * discarded by the identity check — the connection hung until
     * timeout even though both ends were healthy.
     *
     * Now writers hold no TUN reference at all: they call [write],
     * which resolves the live session at write time. Installing a
     * new session retires the old one under its lock, so a writer
     * either completes on the old session before retirement (the
     * packet was valid when sent) or retries on the new session —
     * never writes into a retired/closed session, and never needs
     * a client packet to learn about the rebuild. Existing TCP
     * connections therefore survive rebuilds.
     */
    class TunRouter {
        class Session internal constructor(val sink: (ByteArray) -> Unit) {
            @Volatile var retired = false
                internal set
        }

        @Volatile private var current: Session? = null

        /** Make [sink] the live session; retire the previous one. */
        fun install(sink: (ByteArray) -> Unit): Session {
            val session = Session(sink)
            val old = current
            current = session
            if (old != null) synchronized(old) { old.retired = true }
            return session
        }

        /** No live session (guard off): later writes are dropped. */
        fun retireCurrent() {
            val old = current
            current = null
            if (old != null) synchronized(old) { old.retired = true }
        }

        /**
         * Write to whichever session is live now. Returns false
         * only when there is no live session (or rebuilds raced
         * repeatedly); the packet is never delivered twice and
         * never to a retired session.
         */
        fun write(packet: ByteArray): Boolean {
            repeat(3) {
                val session = current ?: return false
                synchronized(session) {
                    if (!session.retired && current === session) {
                        session.sink(packet)
                        return true
                    }
                }
                // Session swapped while we waited: retry on the new one.
            }
            return false
        }
    }

    const val FLAG_FIN = 0x01
    const val FLAG_SYN = 0x02
    const val FLAG_RST = 0x04
    const val FLAG_PSH = 0x08
    const val FLAG_ACK = 0x10

    fun isDnsPort(port: Int) = port == 53 || port == 853

    /** Parse one IP packet; null if malformed / fragmented / truncated. */
    fun parse(buf: ByteArray, len: Int): Parsed? {
        if (len < 20 || len > buf.size) return null
        val version = (buf[0].toInt() shr 4) and 0x0F
        return when (version) {
            4 -> parseV4(buf, len)
            6 -> parseV6(buf, len)
            else -> null
        }
    }

    private fun parseV4(buf: ByteArray, len: Int): Parsed? {
        val ihl = (buf[0].toInt() and 0x0F) * 4
        if (ihl < 20 || len < ihl) return null
        val total = u16(buf, 2)
        if (total < ihl || total > len) return null
        val frag = u16(buf, 6)
        if (frag and 0x3FFF != 0) return null // fragmented: drop, never reassemble
        val proto = buf[9].toInt() and 0xFF
        return finish(4, buf.copyOfRange(12, 16), buf.copyOfRange(16, 20),
            proto, ihl, total, buf)
    }

    private fun parseV6(buf: ByteArray, len: Int): Parsed? {
        if (len < 40) return null
        val payloadLen = u16(buf, 4)
        val total = 40 + payloadLen
        if (payloadLen == 0 || total > len) return null
        var next = buf[6].toInt() and 0xFF
        var off = 40
        // Walk a bounded chain of extension headers; fragment header = drop.
        var hops = 0
        while (next == 0 || next == 43 || next == 60 || next == 44) {
            if (next == 44) {
                // Atomic fragment only (offset 0, M=0); else drop.
                if (off + 8 > total) return null
                if (u16(buf, off + 2) and 0xFFF9 != 0) return null
                if (++hops > 8) return null
                next = buf[off].toInt() and 0xFF
                off += 8
                continue
            }
            if (next == 43 && off + 4 <= total && buf[off + 3].toInt() != 0) {
                return null // routing segments left: dst not final
            }
            if (++hops > 8 || off + 2 > total) return null
            val extLen = ((buf[off + 1].toInt() and 0xFF) + 1) * 8
            next = buf[off].toInt() and 0xFF
            off += extLen
            if (off > total) return null
        }
        return finish(6, buf.copyOfRange(8, 24), buf.copyOfRange(24, 40),
            next, off, total, buf)
    }

    private fun finish(
        version: Int, src: ByteArray, dst: ByteArray, proto: Int,
        ipHeaderLen: Int, total: Int, buf: ByteArray
    ): Parsed? {
        if (proto != 6 && proto != 17) {
            return Parsed(version, src, dst, proto, ipHeaderLen, total,
                0, 0, 0, 0, 0, ByteArray(0), buf.copyOf(total))
        }
        if (total < ipHeaderLen + 8) return null
        val t = ipHeaderLen
        val srcPort = u16(buf, t)
        val dstPort = u16(buf, t + 2)
        if (proto == 17) {
            val udpLen = u16(buf, t + 4)
            if (udpLen < 8 || t + udpLen > total) return null
            val payload = buf.copyOfRange(t + 8, t + udpLen)
            return Parsed(version, src, dst, proto, ipHeaderLen, total,
                srcPort, dstPort, 0, 0, 0, payload, buf.copyOf(total))
        }
        if (total < t + 20) return null
        val dataOff = ((buf[t + 12].toInt() shr 4) and 0x0F) * 4
        if (dataOff < 20 || t + dataOff > total) return null
        val seq = u32(buf, t + 4)
        val ack = u32(buf, t + 8)
        val flags = buf[t + 13].toInt() and 0x3F
        val payload = buf.copyOfRange(t + dataOff, total)
        return Parsed(version, src, dst, proto, ipHeaderLen, total,
            srcPort, dstPort, seq, ack, flags, payload, buf.copyOf(total))
    }

    /**
     * Decide one TUN packet via the Rust core. Returns null for
     * malformed/drop packets. Encoding: see process_packet in Rust.
     */
    fun process(buf: ByteArray, len: Int): Parsed? {
        if (RustCore.isLoaded) {
            val enc = runCatching { RustCore.packetProcess(buf, len) }.getOrNull()
            if (enc != null && enc.isNotEmpty()) {
                if (enc.size == 1) return null // KIND_DROP, malformed
                return runCatching { decode(enc) }.getOrNull()
                    ?: fallbackProcess(buf, len)
            }
        }
        return fallbackProcess(buf, len)
    }

    private fun fallbackProcess(buf: ByteArray, len: Int): Parsed? {
        val p = parse(buf, len) ?: return null
        val kind = classify(p)
        val reply = when (kind) {
            Kind.TCP_RST -> tcpRst(p)
            Kind.UDP_ICMP -> icmpUnreachable(p)
            else -> null
        }
        return Parsed(p.version, p.src, p.dst, p.protocol, p.headerLen,
            p.totalLen, p.srcPort, p.dstPort, p.tcpSeq, p.tcpAck,
            p.tcpFlags, p.payload, p.raw, kind, reply)
    }

    private fun decode(enc: ByteArray): Parsed {
        var i = 0
        fun u8() = enc[i++].toInt() and 0xFF
        fun u16v(): Int { val v = u16(enc, i); i += 2; return v }
        fun u32v(): Long { val v = u32(enc, i); i += 4; return v }
        fun bytes(n: Int): ByteArray {
            val v = enc.copyOfRange(i, i + n); i += n; return v
        }
        val kind = when (u8()) {
            1 -> Kind.TCP_RST
            2 -> Kind.UDP_ICMP
            3 -> Kind.DNS_UDP
            4 -> Kind.DNS_TCP
            else -> Kind.DROP
        }
        val version = u8()
        val proto = u8()
        val srcPort = u16v()
        val dstPort = u16v()
        val seq = u32v()
        val ack = u32v()
        val flags = u8()
        val src = bytes(u8())
        val dst = bytes(u8())
        val payload = bytes(u16v())
        val replyLen = u16v()
        val reply = if (replyLen > 0) bytes(replyLen) else null
        val raw = bytes(u16v())
        return Parsed(version, src, dst, proto, if (version == 4) 20 else 40,
            raw.size, srcPort, dstPort, seq, ack, flags, payload, raw, kind, reply)
    }

    fun classify(p: Parsed): Kind = when {
        p.protocol == 17 && isDnsPort(p.dstPort) -> Kind.DNS_UDP
        p.protocol == 6 && isDnsPort(p.dstPort) -> Kind.DNS_TCP
        p.protocol == 6 -> if (p.isRst) Kind.DROP else Kind.TCP_RST
        p.protocol == 17 -> Kind.UDP_ICMP
        else -> Kind.DROP
    }

    // ------------------------------------------------------------ replies

    /** RST answering a blocked TCP packet (RFC 793 reset generation). */
    fun tcpRst(p: Parsed): ByteArray {
        val segLen = p.payload.size + (if (p.isSyn) 1 else 0) + (if (p.isFin) 1 else 0)
        return if (p.isAck) {
            tcpSegment(p, seq = p.tcpAck, ack = 0, flags = FLAG_RST, payload = ByteArray(0))
        } else {
            tcpSegment(p, seq = 0, ack = (p.tcpSeq + segLen) and 0xFFFFFFFFL,
                flags = FLAG_RST or FLAG_ACK, payload = ByteArray(0))
        }
    }

    /** ICMP(v6) destination/port unreachable answering blocked UDP. */
    fun icmpUnreachable(p: Parsed): ByteArray {
        return if (p.version == 4) {
            val quoteLen = minOf(p.totalLen, p.headerLen + 8)
            val icmp = ByteArray(8 + quoteLen)
            icmp[0] = 3; icmp[1] = 3 // destination unreachable, port unreachable
            System.arraycopy(p.raw, 0, icmp, 8, quoteLen)
            put16(icmp, 2, checksum(icmp, 0, icmp.size))
            ipPacket(p, proto = 1, payload = icmp)
        } else {
            val quoteLen = minOf(p.totalLen, 1280 - 40 - 8)
            val icmp = ByteArray(8 + quoteLen)
            icmp[0] = 1; icmp[1] = 4 // destination unreachable, port unreachable
            System.arraycopy(p.raw, 0, icmp, 8, quoteLen)
            put16(icmp, 2, pseudoChecksum(p.dst, p.src, 58, icmp))
            ipPacket(p, proto = 58, payload = icmp)
        }
    }

    /** UDP reply carrying a forwarded DNS response back to the app. */
    fun udpReply(p: Parsed, payload: ByteArray): ByteArray {
        if (RustCore.isLoaded) {
            runCatching { RustCore.udpReply(p.raw, payload) }.getOrNull()
                ?.let { return it }
        }
        return udpReplyLocal(p, payload)
    }

    private fun udpReplyLocal(p: Parsed, payload: ByteArray): ByteArray {
        val udp = ByteArray(8 + payload.size)
        put16(udp, 0, p.dstPort)
        put16(udp, 2, p.srcPort)
        put16(udp, 4, udp.size)
        System.arraycopy(payload, 0, udp, 8, payload.size)
        var sum = pseudoChecksum(p.dst, p.src, 17, udp)
        if (sum == 0) sum = 0xFFFF
        put16(udp, 6, sum)
        return ipPacket(p, proto = 17, payload = udp)
    }

    /** TCP segment from the (forwarded) DNS server side back to the app. */
    fun tcpSegment(
        p: Parsed, seq: Long, ack: Long, flags: Int, payload: ByteArray
    ): ByteArray {
        if (RustCore.isLoaded) {
            runCatching { RustCore.tcpSegment(p.raw, seq, ack, flags, payload) }
                .getOrNull()?.let { return it }
        }
        return tcpSegmentLocal(p, seq, ack, flags, payload)
    }

    private fun tcpSegmentLocal(
        p: Parsed, seq: Long, ack: Long, flags: Int, payload: ByteArray
    ): ByteArray {
        val tcp = ByteArray(20 + payload.size)
        put16(tcp, 0, p.dstPort)
        put16(tcp, 2, p.srcPort)
        put32(tcp, 4, seq)
        put32(tcp, 8, ack)
        tcp[12] = (5 shl 4).toByte()
        tcp[13] = flags.toByte()
        put16(tcp, 14, 65535) // window
        System.arraycopy(payload, 0, tcp, 20, payload.size)
        put16(tcp, 16, pseudoChecksum(p.dst, p.src, 6, tcp))
        return ipPacket(p, proto = 6, payload = tcp)
    }

    /** Wrap a transport payload in an IP header with src/dst swapped. */
    private fun ipPacket(p: Parsed, proto: Int, payload: ByteArray): ByteArray {
        return if (p.version == 4) {
            val out = ByteArray(20 + payload.size)
            out[0] = 0x45
            put16(out, 2, out.size)
            out[8] = 64 // TTL
            out[9] = proto.toByte()
            System.arraycopy(p.dst, 0, out, 12, 4)
            System.arraycopy(p.src, 0, out, 16, 4)
            put16(out, 10, checksum(out, 0, 20))
            System.arraycopy(payload, 0, out, 20, payload.size)
            out
        } else {
            val out = ByteArray(40 + payload.size)
            out[0] = 0x60
            put16(out, 4, payload.size)
            out[6] = proto.toByte()
            out[7] = 64 // hop limit
            System.arraycopy(p.dst, 0, out, 8, 16)
            System.arraycopy(p.src, 0, out, 24, 16)
            System.arraycopy(payload, 0, out, 40, payload.size)
            out
        }
    }

    // ------------------------------------------------------------ helpers

    fun u16(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun u32(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF)

    fun put16(b: ByteArray, off: Int, v: Int) {
        b[off] = (v shr 8).toByte()
        b[off + 1] = v.toByte()
    }

    fun put32(b: ByteArray, off: Int, v: Long) {
        b[off] = (v shr 24).toByte()
        b[off + 1] = (v shr 16).toByte()
        b[off + 2] = (v shr 8).toByte()
        b[off + 3] = v.toByte()
    }

    fun checksum(b: ByteArray, off: Int, len: Int): Int {
        var sum = 0L
        var i = off
        val end = off + len
        while (i + 1 < end) {
            sum += u16(b, i).toLong()
            i += 2
        }
        if (i < end) sum += (b[i].toInt() and 0xFF) shl 8
        while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
        return (sum.inv() and 0xFFFF).toInt()
    }

    /** TCP/UDP/ICMPv6 checksum over pseudo-header + segment. */
    fun pseudoChecksum(src: ByteArray, dst: ByteArray, proto: Int, seg: ByteArray): Int {
        val pseudo = ByteArray(src.size + dst.size + 8 + seg.size)
        System.arraycopy(src, 0, pseudo, 0, src.size)
        System.arraycopy(dst, 0, pseudo, src.size, dst.size)
        val at = src.size + dst.size
        if (src.size == 4) {
            pseudo[at + 1] = proto.toByte()
            put16(pseudo, at + 2, seg.size)
            System.arraycopy(seg, 0, pseudo, at + 4, seg.size)
            return checksum(pseudo, 0, at + 4 + seg.size)
        }
        put32(pseudo, at, seg.size.toLong())
        pseudo[at + 7] = proto.toByte()
        System.arraycopy(seg, 0, pseudo, at + 8, seg.size)
        return checksum(pseudo, 0, pseudo.size)
    }
}
