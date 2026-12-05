package com.echo.xcast.miracast.source

import com.echo.xcast.miracast.wire.*
import java.net.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*

/** Optional per-session listener. Failures never escape into the media coroutine scope. */
internal class SourceUibc(local: InetAddress, private val peer: InetAddress,
    private val handler: UibcInputHandler, private val log: (String, String) -> Unit) : AutoCloseable {
    private val server = ServerSocket().apply {
        reuseAddress = true; soTimeout = 200; bind(InetSocketAddress(local, 0), 1)
    }
    val capabilities = handler.capabilities.copy(port = server.localPort)
    @Volatile private var selected = UibcCapabilities.NONE
    @Volatile private var enabled = false
    @Volatile private var playing = false
    @Volatile private var socket: Socket? = null
    private val closed = AtomicBoolean()
    private fun reset() { runCatching { handler.reset() }.onFailure { log("uibc_reset_failed", it.message.orEmpty()) } }
    @Synchronized fun select(value: UibcCapabilities) { selected = capabilities.intersect(value); enabled = selected.available && !closed.get(); reset() }
    @Synchronized fun enable(value: Boolean) { enabled = value && !closed.get(); if (!enabled) reset() }
    @Synchronized fun playing(value: Boolean) { playing = value; if (!value) reset() }
    @Synchronized private fun deliver(event: UibcEvent) {
        if (!enabled || !playing || closed.get()) return
        require(when (event) {
            is UibcEvent.Keyboard -> selected.keyboard
            is UibcEvent.Pointer -> selected.mouse || selected.touch
            is UibcEvent.Scroll -> selected.mouse
        }) { "Unnegotiated UIBC event" }
        handler.accept(event)
    }
    suspend fun run() = withContext(Dispatchers.IO) {
        try {
            while (isActive && !closed.get()) {
                val client = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                socket = client
                client.use {
                    if (closed.get() || it.inetAddress != peer) return@use
                    it.soTimeout = 200; it.tcpNoDelay = true
                    val framer = UibcFramer(); val bytes = ByteArray(2048)
                    try {
                        while (isActive && !closed.get()) {
                            val count = try { it.getInputStream().read(bytes) } catch (_: SocketTimeoutException) { continue }
                            if (count < 0) break
                            framer.feed(bytes, count).forEach(::deliver)
                        }
                    } catch (failure: Exception) {
                        if (!closed.get()) log("uibc_failed", failure.message.orEmpty())
                    } finally { synchronized(this@SourceUibc) { reset() } }
                }
                socket = null
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (!closed.get()) log("uibc_failed", failure.message.orEmpty())
        } finally { close() }
    }
    override fun close() {
        closed.set(true); runCatching { server.close() }; runCatching { socket?.close() }
        enable(false)
    }
}
