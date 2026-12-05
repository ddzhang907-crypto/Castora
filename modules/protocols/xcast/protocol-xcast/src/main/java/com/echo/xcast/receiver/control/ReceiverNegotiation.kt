package com.echo.xcast.receiver.control

import com.echo.xcast.wire.ANDROID_SYSTEM_INPUT
import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.XCastMessages
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.int
import com.echo.xcast.wire.obj
import com.echo.xcast.wire.string

import com.echo.xcast.wire.*
import java.net.InetSocketAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** The implementation owns rollback during prepare; close returns only after all resources retire.
 * Production uses StartupAttempt/shared render budget and a bound UDP/sample consumer.
 */
internal interface ReceiverMediaBackend {
    val videoMirror: Boolean get() = false
    /** Read-only shared capacity hint; prepare atomically reserves the actual renderer. */
    val busy: Boolean get() = false
    val playbackAudio: Boolean get() = false
    val adaptiveBitrate: Boolean get() = false
    val performanceTiers: Boolean get() = false
    val realtimeV2: Boolean get() = false
    val extensions: Set<String> get() = emptySet()
    fun introduce(name: String) = Unit
    fun capabilities(offered: MediaCapabilities?, fallback: MediaCapabilities): MediaCapabilities = fallback
    suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia

    object Unavailable : ReceiverMediaBackend {
        override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia =
            throw NegotiationFailure("NOT_READY")
    }
}

internal interface PreparedMedia : AutoCloseable {
    val udpPort: Int
    val feedbackSsrc: Long
    fun start()
    fun update(config: MediaConfig) { throw NegotiationFailure("NOT_READY") }
    fun fecState(state: FecState) { throw NegotiationFailure("NOT_READY") }
    fun transportBudget(request: TransportBudgetRequest) { throw NegotiationFailure("NOT_READY") }
    suspend fun retire() = close()
}

internal class NegotiationFailure(val code: String) : Exception(code)

internal class ReceiverNegotiation(
    private val scope: CoroutineScope,
    private val deviceId: String,
    private val name: String,
    private val sessionId: String,
    private var media: MediaCapabilities,
    private val peer: InetSocketAddress,
    private val backend: ReceiverMediaBackend = ReceiverMediaBackend.Unavailable,
    private val preparationTimeoutMs: Long = 15_000,
    private val input: ReceiverInputControl? = null,
    private val send: suspend (ControlMessage) -> Unit,
) {
    private enum class State { NEW, IDLE, PREPARING, READY, STREAMING, STOPPED }
    private var state = State.NEW
    private val mutex = Mutex()
    private var highestId = 0L
    private val replies = linkedMapOf<Long, Pair<ControlMessage, ControlMessage>>()
    private var pending: ControlMessage? = null
    private var worker: Job? = null
    private var inputWorker: Job? = null
    private var inputAttempted = false
    private var lease: PreparedMedia? = null
    private var selected: MediaConfig? = null
    private var senderMedia: MediaCapabilities? = null
    private var senderAdaptive = false
    private var senderTiers = false
    private var senderRealtime = false
    private var senderExtensions = emptySet<String>()
    @Volatile var introduced = false
        private set

    suspend fun receive(request: ControlMessage): Boolean = mutex.withLock {
        if (request.version != 1) { send(XCastMessages.error(request, "UNSUPPORTED_VERSION")); return@withLock false }
        if (request.id <= 0) { send(XCastMessages.error(request, "INVALID_MESSAGE")); return@withLock false }
        replies[request.id]?.let { (previous, response) ->
            send(if (previous == request) response else XCastMessages.error(request, "INVALID_MESSAGE"))
            return@withLock previous == request && response.type != "ERROR"
        }
        pending?.takeIf { it.id == request.id }?.let {
            if (it != request) send(XCastMessages.error(request, "INVALID_MESSAGE"))
            return@withLock it == request // one preparation and one eventual response for an in-flight retry
        }
        if (request.id <= highestId) { send(XCastMessages.error(request, "INVALID_MESSAGE")); return@withLock false }
        highestId = request.id
        try {
            if (state == State.NEW) {
                if (request.type != "HELLO") throw NegotiationFailure("INVALID_STATE")
                require(request.sessionId == null)
                request.body.string("senderId", 128)
                val senderName = request.body.string("name", 128)
                request.body["requiredFeatures"]?.let { required ->
                    require(required is JsonArray && required.size <= 16)
                    val supported = XCastMessages.NEGOTIATION_FEATURES + listOfNotNull(
                        "videoMirror".takeIf { backend.videoMirror }, "playbackAudio".takeIf { backend.playbackAudio },
                        "adaptiveBitrate".takeIf { backend.adaptiveBitrate }, "performanceTiers".takeIf { backend.performanceTiers },
                        "realtimeV2".takeIf { backend.realtimeV2 }) + backend.extensions + if (input != null) setOf(ANDROID_SYSTEM_INPUT) else emptySet()
                    if (required.any { it !is JsonPrimitive || !it.isString || it.content !in supported })
                        throw NegotiationFailure("NOT_READY")
                }
                senderMedia = request.body["media"]?.let { MediaCapabilities.parse(request.body.obj("media")) }
                senderAdaptive = (request.body["features"] as? JsonArray)?.contains(JsonPrimitive("adaptiveBitrate")) == true
                senderTiers = (request.body["features"] as? JsonArray)?.contains(JsonPrimitive("performanceTiers")) == true
                senderRealtime = senderTiers && (request.body["features"] as? JsonArray)?.contains(JsonPrimitive("realtimeV2")) == true
                senderExtensions = (request.body["features"] as? JsonArray)?.mapNotNull {
                    (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                }?.toSet() ?: emptySet()
                if (senderTiers && backend.performanceTiers)
                    senderMedia = MediaCapabilities.parse(request.body.obj("performanceMedia"))
                if (senderRealtime && backend.realtimeV2)
                    senderMedia = MediaCapabilities.parse(request.body.obj("realtimeMedia"))
                val extended = senderRealtime && backend.realtimeV2 && "extendedVideo" in senderExtensions && "extendedVideo" in backend.extensions
                if (extended) senderMedia = MediaCapabilities.parse(request.body.obj("extendedVideoMedia"), extended = true)
                media = backend.capabilities(senderMedia, media)
                backend.introduce(senderName)
                if (!extended) media = media.baseline()
                if (!senderRealtime || !backend.realtimeV2) media = media.compatible()
                state = State.IDLE
                introduced = true
                reply(request, ControlMessage("CAPS", request.id, sessionId, buildJsonObject {
                    put("deviceId", deviceId); put("name", name); put("role", "receiver")
                    val features = XCastMessages.NEGOTIATION_FEATURES +
                        listOfNotNull("videoMirror".takeIf { backend.videoMirror }, "playbackAudio".takeIf { backend.playbackAudio },
                            "adaptiveBitrate".takeIf { backend.adaptiveBitrate }, "performanceTiers".takeIf { backend.performanceTiers },
                            "realtimeV2".takeIf { backend.realtimeV2 }) + backend.extensions + if (input != null) setOf(ANDROID_SYSTEM_INPUT) else emptySet()
                    put("features", JsonArray(features.map(::JsonPrimitive)))
                    put("videoMirror", backend.videoMirror); put("playbackAudio", backend.playbackAudio)
                    put("media", media.json()); put("busy", backend.busy)
                    if (extended) put("extendedVideoMedia", media.json(extended = true))
                }))
                return@withLock true
            }
            if (request.sessionId != sessionId) throw NegotiationFailure("INVALID_STATE")
            when (request.type) {
                "PING" -> reply(request, ControlMessage("PONG", request.id, sessionId))
                "STOP" -> {
                    stopLocked()
                    reply(request, ControlMessage("STOPPED", request.id, sessionId))
                }
                "INPUT_OPEN" -> {
                    if (state != State.STREAMING || input == null || ANDROID_SYSTEM_INPUT !in senderExtensions || inputAttempted) {
                        reply(request, ControlMessage("INPUT_READY", request.id, sessionId, buildJsonObject { put("inputPort", 0) }))
                    } else {
                        inputAttempted = true
                        inputWorker = scope.launch {
                            val port = try {
                                withTimeoutOrNull(5_000) { input.open(peer) } ?: 0
                            } catch (cancelled: CancellationException) { throw cancelled }
                            catch (_: Exception) { 0 }
                            mutex.withLock {
                                if (state == State.STREAMING) {
                                    if (port !in 1..65535) runCatching { input.close() }
                                    reply(request, ControlMessage("INPUT_READY", request.id, sessionId,
                                        buildJsonObject { put("inputPort", port.takeIf { it in 1..65535 } ?: 0) }))
                                } else runCatching { input.close() }
                            }
                        }
                    }
                }
                "CONFIG" -> configure(request)
                "FEC_STATE" -> {
                    if (state != State.STREAMING || selected?.fecControl != true) throw NegotiationFailure("INVALID_STATE")
                    val fec = FecState.parse(request.body)
                    if (fec.generation != selected?.generation) throw NegotiationFailure("INVALID_STATE")
                    requireNotNull(lease).fecState(fec)
                    reply(request, ControlMessage("FEC_READY", request.id, sessionId, fec.json()))
                }
                "TRANSPORT_BUDGET" -> {
                    if (state != State.STREAMING || selected?.adaptiveTransport != true) throw NegotiationFailure("INVALID_STATE")
                    val budget = TransportBudgetRequest.parse(request.body)
                    if (budget.generation != selected?.generation) throw NegotiationFailure("INVALID_STATE")
                    requireNotNull(lease).transportBudget(budget)
                    reply(request, ControlMessage("TRANSPORT_READY", request.id, sessionId, budget.json()))
                }
                "UPDATE_TRACKS" -> {
                    if (state != State.STREAMING) throw NegotiationFailure("INVALID_STATE")
                    val config = MediaConfig.parse(request.body)
                    config.validateUpdate(requireNotNull(selected))
                    validate(config)
                    val active = requireNotNull(lease)
                    val ready = MediaReady(config, active.udpPort, active.feedbackSsrc)
                    MediaReady.parse(ready.json(), config)
                    if (config.video != selected?.video) runCatching { input?.invalidate() }
                    active.update(config)
                    selected = config
                    reply(request, ControlMessage("TRACKS_READY", request.id, sessionId, ready.json()))
                }
                "START" -> {
                    // Runtime support is independent of the hardware capability query.
                    if (!backend.videoMirror) throw NegotiationFailure("NOT_READY")
                    if (state != State.READY || request.body.int("generation", 1..Int.MAX_VALUE) != selected?.generation)
                        throw NegotiationFailure("INVALID_STATE")
                    try { requireNotNull(lease).start() } catch (failure: Exception) { stopLocked(); throw failure }
                    state = State.STREAMING
                    reply(request, ControlMessage("STARTED", request.id, sessionId,
                        buildJsonObject { put("generation", requireNotNull(selected).generation) }))
                }
                else -> throw NegotiationFailure("INVALID_STATE")
            }
            true
        } catch (failure: NegotiationFailure) {
            reply(request, XCastMessages.error(request, failure.code))
            false
        } catch (failure: CancellationException) { throw failure }
        catch (_: IllegalArgumentException) { reply(request, XCastMessages.error(request, "INVALID_MESSAGE")); false }
        catch (_: IllegalStateException) { reply(request, XCastMessages.error(request, "INVALID_MESSAGE")); false }
        catch (_: Exception) { reply(request, XCastMessages.error(request, "INTERNAL_ERROR")); false }
    }

    private suspend fun configure(request: ControlMessage) {
        if (state !in setOf(State.IDLE, State.READY, State.STREAMING)) throw NegotiationFailure("INVALID_STATE")
        val config = MediaConfig.parse(request.body)
        validate(config)
        selected?.let { previous ->
            if (config.generation <= previous.generation || config.video.ssrc == previous.video.ssrc ||
                (config.audio != null && config.audio?.ssrc == previous.audio?.ssrc)) throw NegotiationFailure("INVALID_STATE")
        }
        prepare(request, config)
    }

    private fun validate(config: MediaConfig) {
        if (config.adaptiveBitrate && (!backend.adaptiveBitrate || !senderAdaptive)) throw NegotiationFailure("NOT_READY")
        if (config.performanceTiers && (!backend.performanceTiers || !senderTiers)) throw NegotiationFailure("NOT_READY")
        if (config.realtimeV2 && (!backend.realtimeV2 || !senderRealtime)) throw NegotiationFailure("NOT_READY")
        val sender = senderMedia ?: throw NegotiationFailure("INVALID_STATE")
        if (!media.supports(config.video) || !sender.supports(config.video) ||
            !media.supports(config.audio) || !sender.supports(config.audio)) throw NegotiationFailure("UNSUPPORTED_MEDIA")
        val required = listOfNotNull("trackUpdates".takeIf { config.trackUpdates },
            "congestionFeedback".takeIf { config.congestionFeedback }, "shortFec".takeIf { config.shortFec },
            "burstTolerance".takeIf { config.burstTolerance }, "fecControl".takeIf { config.fecControl },
            "adaptiveTransport".takeIf { config.adaptiveTransport }, "extendedVideo".takeIf { config.extendedVideo })
        if (required.any { it !in senderExtensions || it !in backend.extensions }) throw NegotiationFailure("NOT_READY")
        if (!backend.videoMirror || (config.audio != null && !backend.playbackAudio)) throw NegotiationFailure("NOT_READY")
    }

    private suspend fun prepare(request: ControlMessage, config: MediaConfig) {
        // Reconfiguration explicitly retires the previous generation before preparing the next one.
        runCatching { input?.invalidate() }
        lease?.retire()
        lease = null
        state = State.PREPARING
        pending = request
        // Establish cleanup before dispatching so an immediate STOP retires this preparation.
        worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var prepared: PreparedMedia? = null
            var failureCode: String? = null
            try {
                yield()
                withTimeout(preparationTimeoutMs) {
                    prepared = backend.prepare(config, InetSocketAddress(peer.address, config.udpPort))
                }
                val ready = MediaReady(config, requireNotNull(prepared).udpPort, requireNotNull(prepared).feedbackSsrc)
                MediaReady.parse(ready.json(), config) // never expose invalid ports or SSRC from a backend
                mutex.withLock {
                    ensureActive()
                    if (state == State.PREPARING && pending == request) {
                        lease = prepared
                        prepared = null
                        selected = config
                        state = State.READY
                        pending = null
                        reply(request, ControlMessage("READY", request.id, sessionId, ready.json()))
                    }
                }
            } catch (_: TimeoutCancellationException) { failureCode = "TIMEOUT" }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: NegotiationFailure) { failureCode = failure.code }
            catch (_: Exception) { failureCode = "INTERNAL_ERROR" }
            finally {
                withContext(NonCancellable) {
                    mutex.withLock {
                        prepared?.retire()
                        if (state == State.PREPARING && pending == request) {
                            state = State.IDLE
                            pending = null
                            reply(request, XCastMessages.error(request, failureCode ?: "INTERNAL_ERROR"))
                        }
                    }
                }
            }
        }
    }

    private suspend fun reply(request: ControlMessage, response: ControlMessage) {
        replies[request.id] = request to response
        // Keep retained request/response data bounded even for maximum-size JSON messages.
        while (replies.size > 8) replies.remove(replies.keys.first())
        send(response)
    }

    private suspend fun stopLocked() {
        state = State.STOPPED
        inputWorker?.cancel()
        runCatching { input?.close() }
        pending = null
        worker?.cancel()
        lease?.retire()
        lease = null
    }

    suspend fun close() {
        val retiring = mutex.withLock { stopLocked(); worker }
        retiring?.join()
    }
}
