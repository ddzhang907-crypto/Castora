package com.echo.xcast.miracast.rtsp

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Called on the connection's IO worker. A cancelled attempt never hands off its socket. */
object P2pTcpConnector {
    suspend fun connect(local: InetAddress, remote: InetAddress, port: Int, timeoutMs: Long,
        allocated: (Socket) -> Unit): Socket {
        val channel = SocketChannel.open()
        var handedOff = false
        try {
            val socket = channel.socket()
            allocated(socket)
            socket.bind(InetSocketAddress(local, 0))
            socket.tcpNoDelay = true
            channel.configureBlocking(false)
            Selector.open().use { selector ->
                channel.register(selector, SelectionKey.OP_CONNECT)
                val until = System.nanoTime() + timeoutMs * 1_000_000
                if (!channel.connect(InetSocketAddress(remote, port))) {
                    while (!channel.finishConnect()) {
                        currentCoroutineContext().ensureActive()
                        val remaining = (until - System.nanoTime()) / 1_000_000
                        if (remaining <= 0) throw SocketTimeoutException("P2P TCP connect exceeded ${timeoutMs}ms")
                        selector.select(minOf(remaining, 25L))
                        selector.selectedKeys().clear()
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            channel.configureBlocking(true)
            handedOff = true
            return socket
        } finally { if (!handedOff) channel.close() }
    }
}
