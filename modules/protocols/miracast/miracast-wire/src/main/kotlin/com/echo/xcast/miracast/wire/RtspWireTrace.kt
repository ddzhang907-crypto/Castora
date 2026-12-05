package com.echo.xcast.miracast.wire

import java.util.UUID

/** Complete control messages, bounded per log entry rather than per session or handshake. */
class RtspWireTrace(
    private val role: Role,
    private val diagnostic: (String) -> Unit,
    private val connection: String = UUID.randomUUID().toString(),
) {
    enum class Role { SOURCE, SINK }
    private var event = 0L

    fun received(message: RtspMessage, wire: ByteArray) = record(message, wire, received = true)
    /** Call after the complete message has been written to the socket. */
    fun sent(message: RtspMessage, wire: ByteArray) = record(message, wire, received = false)

    // Source reads and writes on separate workers; keep each message's parts together.
    @Synchronized private fun record(message: RtspMessage, wire: ByteArray, received: Boolean) {
        val peer = if (role == Role.SOURCE) Role.SINK else Role.SOURCE
        val from = if (received) peer else role
        val to = if (received) role else peer
        val identity = "role=$role connection=$connection event=${++event} " +
            "dir=${if (received) "rx" else "tx"} from=$from to=$to kind=${message.status ?: message.method} cseq=${message.cseq}"
        // Escape actual bytes before normalization, including UTF-8 and CR/LF. Split at wire
        // line boundaries for readable headers/body, and split long lines below Logcat limits.
        val parts = mutableListOf<String>()
        val part = StringBuilder()
        fun flush() { if (part.isNotEmpty()) { parts += part.toString(); part.setLength(0) } }
        for (byte in wire) {
            val value = byte.toInt() and 0xff
            val escaped = when (value) {
                13 -> "\\r"
                10 -> "\\n"
                9 -> "\\t"
                92 -> "\\\\"
                in 32..126 -> value.toChar().toString()
                else -> "\\x" + value.toString(16).padStart(2, '0')
            }
            if (part.length + escaped.length > 1000) flush()
            part.append(escaped)
            if (value == 10) flush()
        }
        flush()
        parts.forEachIndexed { index, data ->
            diagnostic("RTSP wire $identity format=escaped-bytes bytes=${wire.size} " +
                "capturedBytes=${wire.size} truncated=false part=${index + 1}/${parts.size} data=$data")
        }
    }
}
