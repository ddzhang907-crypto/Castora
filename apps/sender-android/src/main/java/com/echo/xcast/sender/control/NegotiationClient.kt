package com.echo.xcast.sender.control

import com.echo.xcast.wire.ANDROID_SYSTEM_INPUT
import com.echo.xcast.wire.ControlIdleTimeout
import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.ReceiverHello
import com.echo.xcast.wire.WireCodec
import com.echo.xcast.wire.XCastMessages
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.int
import com.echo.xcast.wire.string

import com.echo.xcast.wire.*
import java.io.EOFException
import java.net.Socket
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal class RemoteNegotiationFailure(val code: String) : Exception(code)

/** One reader dispatches out-of-order replies; heartbeat remains independent of CONFIG preparation. */
internal class NegotiationClient(private val socket: Socket, private val scope: CoroutineScope,
    private val idleWindowMs: Long = ControlIdleTimeout.WINDOW_MS, private val heartbeatMs: Long = 2_000,
    private val remoteInput: Boolean = false,
    private val inputTimeoutMs: Long = 5_000,
    private val controlState: (ControlIdleTimeout.State) -> Unit = {}) {
    private val writeMutex = Mutex()
    private val mediaMutex = Mutex()
    private data class Pending(val type: String, val response: CompletableDeferred<ControlMessage>)
    private val pending = mutableMapOf<Long, Pending>()
    private val optionalReplies = linkedMapOf<Long, String>()
    private var nextId = 0L
    @Volatile private var hello: ReceiverHello? = null
    @Volatile private var ready: MediaReady? = null
    @Volatile private var stopped = false
    private var started = false
    @Volatile private var idleTimeout: ControlIdleTimeout? = null

    suspend fun run(senderId: String, name: String, media: MediaCapabilities, expectedId: String?,
        connected: suspend (ReceiverHello) -> Unit): Unit = coroutineScope {
        val helloDeadline = nowMs() + 5_000
        fun remainingMs(): Int = idleTimeout?.remainingMs(nowMs()) ?: (helloDeadline - nowMs()).also {
            if (it <= 0) throw SocketTimeoutException("HELLO deadline")
        }.toInt()
        val watchdog = launch(Dispatchers.IO) {
            while (isActive) {
                delay(100)
                try { remainingMs() }
                catch (timeout: SocketTimeoutException) { socket.close(); throw timeout }
            }
        }
        val reader = launch(Dispatchers.IO) {
            try {
                while (isActive) {
                    val message = WireCodec.read(socket.getInputStream(), onReadTimeout = { remainingMs() }) {
                        socket.soTimeout = remainingMs()
                    } ?: throw EOFException("Control connection closed")
                    require(message.version == 1 && message.id > 0)
                    val (waiting, optionalType) = synchronized(pending) { pending[message.id] to optionalReplies[message.id] }
                    val type = waiting?.type ?: checkNotNull(optionalType) { "Unexpected response ID" }
                    require(type == "HELLO" || message.sessionId == hello?.sessionId)
                    require(message.type == "ERROR" || message.type == responseType(type))
                    idleTimeout?.received(nowMs())
                    if (waiting != null) check(waiting.response.complete(message) || optionalType != null) { "Duplicate response" }
                }
            } catch (failure: Exception) {
                ensureActive()
                if (!stopped || !socket.isClosed) throw failure
            }
        }
        try {
            val response = request("HELLO", XCastMessages.hello(1, senderId, name, media, adaptiveBitrate = true,
                performanceTiers = true, realtimeV2 = true, extensions = setOf("trackUpdates", "congestionFeedback", "shortFec", "burstTolerance", "fecControl", "adaptiveTransport", "extendedVideo") + if (remoteInput) setOf(ANDROID_SYSTEM_INPUT) else emptySet()).body, 5_000)
            val receiver = XCastMessages.receiver(response, response.id, expectedId)
            hello = receiver
            idleTimeout = ControlIdleTimeout(nowMs(), idleWindowMs, controlState)
            launch {
                while (isActive) {
                    delay(heartbeatMs)
                    // One unanswered heartbeat is nonfatal. Retain its ID for a late PONG;
                    // the shared receive watchdog owns the consecutive idle windows.
                    try { require(request("PING", timeoutMs = idleWindowMs, optional = true).type == "PONG") }
                    catch (_: SocketTimeoutException) { }
                }
            }
            connected(receiver)
            awaitCancellation()
        } finally {
            watchdog.cancel()
            reader.cancel()
            socket.close() // cancel the reader before unblocking it, preserving the original failure
            synchronized(pending) { pending.values.forEach { it.response.cancel() }; pending.clear(); optionalReplies.clear() }
        }
    }

    suspend fun configure(config: MediaConfig): MediaReady = mediaMutex.withLock {
        check(!stopped && hello?.media != null)
        MediaConfig.parse(config.json())
        ready?.let { check(config.generation > it.config.generation && config.video.ssrc != it.config.video.ssrc) }
        val response = request("CONFIG", config.json(), if (ready == null) 15_000 else idleWindowMs * 2)
        require(response.type == "READY")
        check(!stopped)
        MediaReady.parse(response.body, config).also { ready = it; started = false }
    }

    suspend fun start() = mediaMutex.withLock {
        check(!stopped && !started)
        val generation = checkNotNull(ready).config.generation
        val response = request("START", buildJsonObject { put("generation", generation) })
        require(response.type == "STARTED" && response.body.int("generation") == generation)
        check(!stopped)
        started = true
    }

    suspend fun updateTracks(config: MediaConfig): MediaReady = mediaMutex.withLock {
        check(!stopped && started && "trackUpdates" in requireNotNull(hello).features)
        config.validateUpdate(requireNotNull(ready).config)
        MediaConfig.parse(config.json())
        val response = request("UPDATE_TRACKS", config.json())
        require(response.type == "TRACKS_READY")
        check(!stopped)
        MediaReady.parse(response.body, config).also {
            check(it.udpPort == ready?.udpPort && it.feedbackSsrc == ready?.feedbackSsrc)
            ready = it
        }
    }

    suspend fun openInput(): Int {
        if (stopped || !started || ANDROID_SYSTEM_INPUT !in hello?.features.orEmpty()) return 0
        return try {
            val response = request("INPUT_OPEN", timeoutMs = inputTimeoutMs, optional = true)
            response.body.int("inputPort", 0..65535)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { 0 }
    }

    suspend fun fecState(state: FecState): Boolean = mediaMutex.withLock {
        if (stopped || !started || ready?.config?.fecControl != true || ready?.config?.generation != state.generation) return@withLock false
        try {
            val response = request("FEC_STATE", state.json(), 1_000, optional = true)
            response.type == "FEC_READY" && FecState.parse(response.body) == state
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    suspend fun transportBudget(budget: TransportBudgetRequest): Boolean = mediaMutex.withLock {
        if (stopped || !started || ready?.config?.adaptiveTransport != true || ready?.config?.generation != budget.generation) return@withLock false
        try {
            val response = request("TRANSPORT_BUDGET", budget.json(), 1_000, optional = true)
            response.type == "TRANSPORT_READY" && TransportBudgetRequest.parse(response.body) == budget
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    }

    suspend fun stop() {
        stopped = true
        ready = null
        try {
            if (hello != null) require(request("STOP", timeoutMs = 500).type == "STOPPED")
        } finally { socket.close() }
    }

    private suspend fun request(type: String, body: kotlinx.serialization.json.JsonObject = buildJsonObject {},
        timeoutMs: Long = idleWindowMs * 2, optional: Boolean = false): ControlMessage {
        val response = CompletableDeferred<ControlMessage>()
        var id = 0L
        // An independent watchdog also interrupts a TCP write blocked inside platform IO.
        val timer = scope.launch(Dispatchers.IO) {
            delay(timeoutMs)
            if (response.completeExceptionally(SocketTimeoutException("$type deadline")) && !optional) socket.close()
        }
        try {
            writeMutex.withLock {
                id = ++nextId
                synchronized(pending) {
                    check(pending.size < 8); pending[id] = Pending(type, response)
                    if (optional) {
                        optionalReplies[id] = type
                        while (optionalReplies.size > 64) optionalReplies.remove(optionalReplies.keys.first())
                    }
                }
                withContext(Dispatchers.IO) {
                    WireCodec.write(socket.getOutputStream(), ControlMessage(type, id, hello?.sessionId, body))
                }
            }
            val message = response.await()
            require(message.id == id && (type == "HELLO" || message.sessionId == hello?.sessionId))
            if (message.type == "ERROR") throw RemoteNegotiationFailure(message.body.string("code"))
            return message
        } finally {
            timer.cancel()
            synchronized(pending) { pending.remove(id) }
        }
    }

    private fun responseType(type: String) = when (type) {
        "INPUT_OPEN" -> "INPUT_READY"; "HELLO" -> "CAPS"; "PING" -> "PONG"; "CONFIG" -> "READY"; "START" -> "STARTED"
        "UPDATE_TRACKS" -> "TRACKS_READY"; "FEC_STATE" -> "FEC_READY"
        "TRANSPORT_BUDGET" -> "TRANSPORT_READY"; "STOP" -> "STOPPED"
        else -> error("Unknown control request")
    }
    private fun nowMs() = System.nanoTime() / 1_000_000
}
