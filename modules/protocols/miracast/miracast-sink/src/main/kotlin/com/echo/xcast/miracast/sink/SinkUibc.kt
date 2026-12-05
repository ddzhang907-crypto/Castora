package com.echo.xcast.miracast.sink

import com.echo.xcast.miracast.wire.*
import java.net.*
import java.util.ArrayDeque
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Host owns activation; negotiation alone never authorizes user input. */
class SinkUibc : AutoCloseable {
    private val readiness = MutableStateFlow(false)
    val available = readiness.asStateFlow()
    @Synchronized private fun updateReadiness() { readiness.value = connected && enabled && !closed && !paused && capabilities.available }
    @Volatile var capabilities = UibcCapabilities.NONE; private set
    @Volatile var connected = false; private set
    @Volatile private var enabled = false
    @Volatile private var active = false
    @Volatile private var paused = false
    @Synchronized fun setPaused(value: Boolean) { paused = value; if (value) deactivate(); updateReadiness() }
    @Volatile private var closed = false
    @Volatile private var socket: Socket? = null
    private var job: Job? = null
    private val queue = ArrayDeque<UibcEvent>()
    private var pointer: UibcEvent.Pointer? = null
    @Synchronized fun activate(): Boolean {
        if (!connected || !enabled || closed || paused || !capabilities.available) return false
        active = true; return true
    }
    @Synchronized fun deactivate() {
        active = false; queue.clear()
        // A queued key-up may be discarded here while its key-down was already sent.
        // Always enqueue releases, including on repeated deactivate calls.
        if (capabilities.keyboard) queue.add(UibcEvent.Keyboard(0, emptySet()))
        pointer?.let { queue.add(it.copy(action = 1)) }
    }
    @Synchronized fun offer(event: UibcEvent): Boolean {
        if (!active || !connected || closed || paused || !enabled) return false
        if (!when (event) {
            is UibcEvent.Keyboard -> capabilities.keyboard
            is UibcEvent.Pointer -> capabilities.mouse || capabilities.touch
            is UibcEvent.Scroll -> capabilities.mouse
        }) return false
        if (event is UibcEvent.Pointer && event.action == 2 && (queue.peekLast() as? UibcEvent.Pointer)?.action == 2) queue.removeLast()
        if (queue.size >= 64) { deactivate(); return false }
        when (event) {
            is UibcEvent.Pointer -> pointer = event
            else -> Unit
        }
        queue.add(event); return true
    }
    @Synchronized fun setEnabled(value: Boolean) { enabled = value; if (!value) deactivate(); updateReadiness() }
    fun configure(scope: CoroutineScope, local: InetAddress, peer: InetAddress, selected: UibcCapabilities,
        diagnostic: (String) -> Unit) {
        require(selected.available && selected.port != null)
        // A new capability epoch revokes the old socket and its input ownership.
        job?.cancel(); runCatching { socket?.close() }
        synchronized(this) { active = false; queue.clear(); pointer = null }
        capabilities = UibcCapabilities.SUPPORTED.intersect(selected).copy(port = selected.port)
        connected = false; updateReadiness()
        val client = Socket(); socket = client
        job = scope.launch(Dispatchers.IO) {
            try {
                client.bind(InetSocketAddress(local, 0)); client.connect(InetSocketAddress(peer, selected.port!!), 3000)
                client.tcpNoDelay = true; client.soTimeout = 10
                if (closed || socket !== client) return@launch
                connected = true; updateReadiness(); diagnostic("UIBC connected capabilities=${capabilities.encode()}")
                while (isActive && !closed) {
                    val event = synchronized(this@SinkUibc) { queue.pollFirst() }
                    if (event != null) {
                        val guard = launch(Dispatchers.Default) { delay(1000); client.close() }
                        try { client.getOutputStream().write(UibcCodec.encode(event)) } finally { guard.cancel() }
                    } else {
                        // UIBC has no application acknowledgement. Read only to detect EOF.
                        try { if (client.getInputStream().read() < 0) break else error("Unexpected UIBC reverse data") }
                        catch (_: SocketTimeoutException) { }
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                if (!closed) diagnostic("UIBC unavailable: ${failure.message}")
            } finally {
                client.close()
                if (socket === client) { connected = false; deactivate(); updateReadiness() }
            }
        }
    }
    override fun close() { closed = true; connected = false; deactivate(); updateReadiness(); job?.cancel(); runCatching { socket?.close() } }
}
