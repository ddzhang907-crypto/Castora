package com.echo.xcast.miracast.hdcp.software

import com.echo.xcast.miracast.hdcp.HdcpException
import com.echo.xcast.miracast.wire.HdcpMessageDecoder
import com.echo.xcast.miracast.wire.HdcpMessages
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.ArrayDeque

internal data class ControlMessage(val bytes: ByteArray, val receivedNs: Long) {
    val id get() = bytes[0].toInt() and 255
    val body get() = bytes.copyOfRange(1, bytes.size)
}

/** A single authentication worker owns reads/writes; close from any thread interrupts both. */
internal class HdcpChannel(private val socket: Socket) {
    private val decoder = HdcpMessageDecoder()
    private val messages = ArrayDeque<ControlMessage>()
    private val input = socket.getInputStream()
    private val output = socket.getOutputStream()
    private val buffer = ByteArray(1024)
    private var partialSince = 0L
    init { socket.tcpNoDelay = true }
    fun send(id: Int, body: ByteArray) { output.write(HdcpMessages.message(id, body)); output.flush() }
    fun info(id: Int) { output.write(HdcpMessages.info(id)); output.flush() }
    fun read(deadline: Long): ControlMessage {
        while (messages.isEmpty()) {
            val now = System.nanoTime()
            if (partialSince != 0L && now - partialSince >= 1_000_000_000L) throw HdcpException("Truncated HDCP control message")
            val remaining = minOf(deadline, if (partialSince == 0L) Long.MAX_VALUE else partialSince + 1_000_000_000L) - now
            if (remaining <= 0) throw SocketTimeoutException("HDCP message deadline")
            socket.soTimeout = ((remaining + 999_999) / 1_000_000).coerceIn(1, 1000).toInt()
            val count = try { input.read(buffer) } catch (_: SocketTimeoutException) { continue }
            if (count < 0) { decoder.finish(); throw HdcpException("HDCP peer disconnected") }
            val at = System.nanoTime()
            decoder.feed(buffer.copyOf(count)) { messages.add(ControlMessage(it, at)) }
            partialSince = if (!decoder.hasPartialMessage) 0L else if (partialSince == 0L || messages.isNotEmpty()) at else partialSince
        }
        val message = messages.removeFirst()
        if (message.receivedNs > deadline) throw SocketTimeoutException("HDCP response too late")
        return message
    }
    fun expect(id: Int, deadline: Long): ControlMessage = read(deadline).also {
        if (it.id != id) throw HdcpException("Unexpected HDCP message ${it.id}, expected $id")
    }
}
