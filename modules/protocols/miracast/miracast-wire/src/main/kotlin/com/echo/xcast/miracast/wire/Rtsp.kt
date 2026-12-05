package com.echo.xcast.miracast.wire

import java.io.ByteArrayOutputStream
import java.util.Locale

data class RtspMessage(val startLine: String, val headers: Map<String, String>, val body: String = "") {
    val line get() = startLine
    fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    val cseq get() = header("cseq")?.toIntOrNull() ?: error("Missing RTSP CSeq")
    val status get() = if (startLine.startsWith("RTSP/1.0 ")) startLine.split(' ').getOrNull(1)?.toIntOrNull() else null
    val method get() = startLine.substringBefore(' ')
    fun encode(): ByteArray {
        val data = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append(startLine).append("\r\n")
            headers.filterKeys { !it.equals("content-length", true) }.forEach { (name, value) ->
                require(!name.contains('\n') && !value.contains('\n') && !value.contains('\r'))
                // Parse case-insensitively, emit conventional spelling for vendor RTSP stacks.
                val wireName = if (name == "cseq") "CSeq" else name.split('-').joinToString("-") {
                    it.replaceFirstChar { first -> first.uppercaseChar() }
                }
                append(wireName).append(": ").append(value).append("\r\n")
            }
            if (data.isNotEmpty() || header("content-length") != null || header("content-type") != null) append("Content-Length: ${data.size}\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        return head + data
    }
    companion object {
        fun response(request: RtspMessage, status: Int = 200, body: String = "", headers: Map<String, String> = emptyMap()): RtspMessage {
            val normalized = headers.mapKeys { it.key.lowercase(Locale.ROOT) }
            return RtspMessage("RTSP/1.0 $status ${if (status == 200) "OK" else "Unsupported"}",
                mapOf("cseq" to request.cseq.toString()) + normalized +
                    if (body.isEmpty() || "content-type" in normalized) emptyMap() else mapOf("content-type" to "text/parameters"), body)
        }
    }
}

/** Incremental framing survives arbitrary TCP fragmentation, coalescing and read timeouts. */
class RtspFramer {
    private val pending = ByteArrayOutputStream()
    fun feed(bytes: ByteArray, count: Int = bytes.size,
        onFrame: ((RtspMessage, ByteArray) -> Unit)? = null): List<RtspMessage> {
        require(count in 0..bytes.size && pending.size() + count <= MAX_MESSAGE * 2) { "RTSP input overflow" }
        pending.write(bytes, 0, count)
        val messages = mutableListOf<RtspMessage>()
        var data = pending.toByteArray()
        while (data.isNotEmpty()) {
            val end = (0 until data.size - 3).firstOrNull { data[it] == 13.toByte() && data[it + 1] == 10.toByte() &&
                data[it + 2] == 13.toByte() && data[it + 3] == 10.toByte() }
            if (end == null) { require(data.size <= MAX_HEADER) { "RTSP header overflow" }; break }
            require(end <= MAX_HEADER)
            val lines = String(data, 0, end, Charsets.US_ASCII).split("\r\n")
            require(lines.first().matches(Regex("(?:RTSP/1\\.0 [0-9]{3} .+|[A-Z_]+ [^ ]+ RTSP/1\\.0)")))
            val headers = linkedMapOf<String, String>()
            lines.drop(1).forEach { line ->
                val colon = line.indexOf(':'); require(colon > 0) { "Malformed RTSP header" }
                val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                require(headers.put(key, line.substring(colon + 1).trim()) == null) { "Duplicate RTSP header: $key" }
            }
            val length = headers["content-length"]?.let { it.toIntOrNull() ?: error("Invalid RTSP length") } ?: 0
            require(length in 0..MAX_BODY)
            val size = end + 4 + length
            if (data.size < size) break
            val message = RtspMessage(lines.first(), headers, String(data, end + 4, length, Charsets.UTF_8))
            require(message.cseq >= 0)
            // Capture the actual frame before header normalization/re-encoding loses wire spelling.
            onFrame?.invoke(message, data.copyOfRange(0, size))
            messages += message
            data = data.copyOfRange(size, data.size)
        }
        pending.reset(); pending.write(data)
        return messages
    }
    companion object {
        const val MAX_HEADER = 16 * 1024
        const val MAX_BODY = 48 * 1024
        const val MAX_MESSAGE = MAX_HEADER + MAX_BODY + 4
    }
}
