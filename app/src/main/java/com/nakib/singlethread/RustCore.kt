package com.nakib.singlethread

/**
 * JNI bridge to the Rust core. Decision logic (blocked set) and all
 * packet/DNS classification + reply crafting live in Rust; Kotlin is
 * only the Android shell (VpnService, UsageStats, notification, UI,
 * sockets/threads). Kotlin fallbacks exist only so the guard still
 * works if the native library somehow fails to load.
 */
object RustCore {
    private var loaded = false

    init {
        try {
            System.loadLibrary("singlethread_core")
            loaded = true
        } catch (e: Throwable) {
            loaded = false
        }
    }

    val isLoaded: Boolean get() = loaded

    @JvmStatic
    private external fun decide(input: String): String?

    @JvmStatic
    external fun packetProcess(packet: ByteArray, len: Int): ByteArray?

    @JvmStatic
    external fun udpReply(template: ByteArray, payload: ByteArray): ByteArray?

    @JvmStatic
    external fun tcpSegment(
        template: ByteArray, seq: Long, ack: Long, flags: Int, payload: ByteArray
    ): ByteArray?

    /**
     * Returns the blocked package set. Falls back to the same rule in
     * Kotlin if the native library failed to load, so the guard never
     * silently stops working.
     */
    fun blocked(
        foreground: String?, whitelist: Set<String>, candidatesJoined: String
    ): List<String> {
        if (loaded) {
            // Candidates arrive pre-joined (cached by the caller) so
            // the 1 s poll does not rebuild a big string every tick.
            val input = (foreground ?: "-") + "\n" +
                whitelist.joinToString(",") + "\n" + candidatesJoined
            val out = runCatching { decide(input) }.getOrNull()
            if (out != null) return out.split('\n').filter { it.isNotEmpty() }
        }
        val allowed = whitelist + listOfNotNull(foreground) + "com.nakib.singlethread"
        return candidatesJoined.split('\n')
            .filter { it.isNotEmpty() && it !in allowed }.distinct().sorted()
    }
}
