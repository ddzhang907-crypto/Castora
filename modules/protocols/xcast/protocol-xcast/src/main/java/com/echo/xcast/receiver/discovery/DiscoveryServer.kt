package com.echo.xcast.receiver.discovery

import com.echo.xcast.receiver.control.ReceiverInputControl
import com.echo.xcast.receiver.control.ReceiverMediaBackend
import com.echo.xcast.receiver.control.ReceiverNegotiation

import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.ControlIdleTimeout
import com.echo.xcast.wire.WireCodec
import com.echo.xcast.common.LogSeverity
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.record
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*

/** One bound LAN listener; close unblocks accept, reads and writes before worker retirement. */
internal class DiscoveryServer(
    address: String,
    private val deviceId: String,
    private val deviceName: String,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val media: MediaCapabilities = MediaCapabilities(),
    private val backend: ReceiverMediaBackend = ReceiverMediaBackend.Unavailable,
    private val preparationTimeoutMs: Long = 15_000,
    private val backendFactory: ((CoroutineScope, String, () -> Unit) -> ReceiverMediaBackend)? = null,
    private val inputFactory: ((CoroutineScope, String) -> ReceiverInputControl?)? = null,
    private val log: LogSink = LogSink.NONE,
    private val controlState: (ControlIdleTimeout.State) -> Unit = {},
) : AutoCloseable {
    private val listener = ServerSocket().apply {
        reuseAddress = false
        try {
            bind(InetSocketAddress(InetAddress.getByName(address), 0), 4)
            soTimeout = 250
        } catch (failure: Exception) { close(); throw failure }
    }
    val port: Int get() = listener.localPort
    private val clients = mutableSetOf<Socket>()
    @Volatile private var closed = false

    suspend fun serve() = withContext(Dispatchers.IO) {
        coroutineScope {
            while (isActive && !closed) {
                val socket = try { listener.accept() } catch (_: SocketTimeoutException) { continue }
                catch (failure: IOException) { if (closed) break else throw failure }
                val accepted = synchronized(clients) {
                    // Keep room for short selection probes alongside nine playing mirrors.
                    if (closed || clients.size >= 18 || socket.localAddress != listener.inetAddress) false
                    else clients.add(socket)
                }
                if (!accepted) { socket.close(); continue }
                launch {
                    try { handle(socket) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { runCatching { socket.close() } }
                }
            }
        }
    }

    private suspend fun handle(socket: Socket) = coroutineScope {
        val helloDeadline = nowMs() + 5_000
        val idleTimeout = AtomicReference<ControlIdleTimeout?>()
        val identity = UUID.randomUUID().toString()
        fun remainingMs(): Int = idleTimeout.get()?.remainingMs(nowMs()) ?: (helloDeadline - nowMs()).also {
            if (it <= 0) throw SocketTimeoutException("HELLO deadline")
        }.toInt()
        val activeBackend = backendFactory?.invoke(this, identity) { socket.close() } ?: backend
        val handshake = ReceiverNegotiation(this, deviceId, deviceName, identity, media,
            socket.remoteSocketAddress as InetSocketAddress, activeBackend, preparationTimeoutMs, inputFactory?.invoke(this, identity)) { response ->
            if (response.type == "CAPS" && idleTimeout.get() == null) {
                idleTimeout.set(ControlIdleTimeout(nowMs()) { state ->
                    val message = if (state == ControlIdleTimeout.State.EXPIRED)
                        "event=session_timeout_disconnect protocol=xcast session=$identity source=${socket.inetAddress.hostAddress} " +
                            "reason=ping_missing timeoutMs=${2 * ControlIdleTimeout.WINDOW_MS} elapsedMs=${idleTimeout.get()?.idleMs(nowMs())}"
                    else "control=$identity state=$state idleWindowMs=${ControlIdleTimeout.WINDOW_MS}"
                    val level = if (state == ControlIdleTimeout.State.EXPIRED) LogSeverity.WARN else LogSeverity.INFO
                    log.record(level, "XCast", message)
                    controlState(state)
                })
            }
            WireCodec.write(socket.getOutputStream(), response)
            if (response.type == "ERROR" && response.body["code"] == kotlinx.serialization.json.JsonPrimitive("RESOURCE_EXHAUSTED"))
                socket.close()
        }
        // A read timeout alone does not protect a blocked TCP write or a trickling peer.
        val watchdog = launch {
            while (isActive) {
                delay(100)
                try { remainingMs() }
                catch (_: SocketTimeoutException) { socket.close(); break }
            }
        }
        try {
            socket.tcpNoDelay = true
            socket.getInputStream().use { input ->
                while (isActive && !closed) {
                    val request = WireCodec.read(input, onReadTimeout = { remainingMs() }) {
                        socket.soTimeout = remainingMs()
                    } ?: break
                    if (handshake.receive(request) && request.type == "PING") idleTimeout.get()?.received(nowMs())
                    if (request.version != 1) break
                }
            }
        } catch (_: IOException) {
            // A failed client never fails the listener or another protocol.
        } catch (_: IllegalArgumentException) {
            // Invalid bounded frames terminate only this connection.
        } catch (_: IllegalStateException) {
            // Required JSON fields absent.
        } finally {
            watchdog.cancel()
            runCatching { socket.close() }
            withContext(NonCancellable) { handshake.close() }
            synchronized(clients) { clients.remove(socket) }
        }
    }

    override fun close() {
        closed = true
        runCatching { listener.close() }
        synchronized(clients) { clients.forEach { runCatching { it.close() } }; clients.clear() }
    }
}
