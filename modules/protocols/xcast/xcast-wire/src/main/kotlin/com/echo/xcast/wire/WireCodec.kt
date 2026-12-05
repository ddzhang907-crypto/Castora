package com.echo.xcast.wire

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.*

/** Bounded framing shared by both peers; no Android, socket or application lifecycle ownership. */
object WireCodec {
    const val MAX_BYTES = 65_536
    private val json = Json

    fun encode(message: ControlMessage): ByteArray {
        require(message.id >= 0 && message.type.length in 1..64)
        val payload = buildJsonObject {
            put("v", message.version); put("type", message.type); put("id", message.id)
            put("sessionId", message.sessionId?.let(::JsonPrimitive) ?: JsonNull)
            put("body", message.body)
        }.toString().toByteArray(Charsets.UTF_8)
        require(payload.size in 1..MAX_BYTES)
        return ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()
    }

    fun write(output: OutputStream, message: ControlMessage) {
        output.write(encode(message))
        output.flush()
    }

    /** null is a clean EOF before a frame; truncated headers/bodies always fail. */
    fun read(input: InputStream, onReadTimeout: ((SocketTimeoutException) -> Unit)? = null,
        beforeRead: () -> Unit = {}): ControlMessage? {
        val first = readPart(beforeRead, onReadTimeout) { input.read() }
        if (first == -1) return null
        val header = ByteArray(4).also { it[0] = first.toByte() }
        readFully(input, header, 1, beforeRead, onReadTimeout)
        val size = ByteBuffer.wrap(header).int
        require(size in 1..MAX_BYTES) { "Invalid control frame length" }
        val payload = ByteArray(size)
        readFully(input, payload, 0, beforeRead, onReadTimeout)
        return decodePayload(payload)
    }

    fun decodePayload(payload: ByteArray): ControlMessage {
        require(payload.size in 1..MAX_BYTES)
        val text = utf8(payload)
        // Bound parser nesting even when the entire malicious document fits the byte limit.
        var depth = 0
        var quoted = false
        var escaped = false
        for (c in text) {
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> { depth++; require(depth <= 16) { "JSON nesting limit" } }
                '}', ']' -> { depth--; require(depth >= 0) }
            }
        }
        require(depth == 0 && !quoted)
        val value = json.parseToJsonElement(text) as? JsonObject ?: error("Object required")
        fun number(key: String): Long {
            val n = value[key] as? JsonPrimitive ?: error("Missing $key")
            require(!n.isString)
            return requireNotNull(n.longOrNull) { "Invalid $key" }
        }
        val version = number("v").also { require(it in 1..Int.MAX_VALUE.toLong()) }.toInt()
        val id = number("id").also { require(it >= 0) }
        val session = when (val s = value["sessionId"]) {
            null, JsonNull -> null
            else -> { require(s is JsonPrimitive && s.isString && s.content.length in 1..128); s.content }
        }
        return ControlMessage(value.string("type"), id, session,
            value["body"] as? JsonObject ?: error("Missing body"), version)
    }

    fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes)).toString()

    private inline fun readPart(beforeRead: () -> Unit, noinline onReadTimeout: ((SocketTimeoutException) -> Unit)?, read: () -> Int): Int {
        while (true) {
            beforeRead()
            try { return read() }
            catch (timeout: SocketTimeoutException) { if (onReadTimeout == null) throw timeout else onReadTimeout(timeout) }
        }
    }

    private fun readFully(input: InputStream, bytes: ByteArray, start: Int, beforeRead: () -> Unit,
        onReadTimeout: ((SocketTimeoutException) -> Unit)?) {
        var offset = start
        while (offset < bytes.size) {
            // Retry this read, not the frame: bytes before the timeout are still part of it.
            val count = readPart(beforeRead, onReadTimeout) { input.read(bytes, offset, bytes.size - offset) }
            if (count < 0) throw EOFException("Truncated control frame")
            if (count == 0) throw EOFException("No control frame progress")
            offset += count
        }
    }
}
