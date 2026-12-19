package com.nakib.singlethread

// Host-JVM stub so PacketEngineTest can compile without the native
// library; forces the Kotlin fallback path. Not shipped in the APK.
object RustCore {
    val isLoaded: Boolean get() = false
    fun packetProcess(packet: ByteArray, len: Int): ByteArray? = null
    fun udpReply(template: ByteArray, payload: ByteArray): ByteArray? = null
    fun tcpSegment(
        template: ByteArray, seq: Long, ack: Long, flags: Int, payload: ByteArray
    ): ByteArray? = null
}
