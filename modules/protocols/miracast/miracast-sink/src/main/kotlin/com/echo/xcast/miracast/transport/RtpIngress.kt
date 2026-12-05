package com.echo.xcast.miracast.transport

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/** A sole consumer receives a complete datagram and its original monotonic arrival time. */
interface RtpIngress : AutoCloseable {
    /** null means a bounded idle wait; implementations must never truncate accepted datagrams. */
    fun receive(packet: DatagramPacket): Long?
    /** Already received tail data must be considered before expiring an RTP reorder gap. */
    fun pendingArrivalUs(): Long? = null
    fun diagnostics(): String

    fun interface Factory {
        fun open(socket: DatagramSocket, remote: InetAddress, nowUs: () -> Long): RtpIngress
    }

    companion object {
        val DATAGRAM = Factory { socket, _, nowUs -> DatagramRtpIngress(socket, nowUs) }
    }
}

/** JVM/default implementation; Android may inject a batched socket reader. */
private class DatagramRtpIngress(private val socket: DatagramSocket, private val nowUs: () -> Long) : RtpIngress {
    override fun receive(packet: DatagramPacket): Long? = try {
        socket.receive(packet)
        nowUs()
    } catch (_: SocketTimeoutException) { null }
    override fun diagnostics() = "ingress=datagram"
    override fun close() = socket.close()
}
