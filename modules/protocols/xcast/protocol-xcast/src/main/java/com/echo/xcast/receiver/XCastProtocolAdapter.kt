package com.echo.xcast.receiver

import com.echo.xcast.receiver.control.ReceiverCodecCapabilities
import com.echo.xcast.receiver.control.XCastRemoteInput
import com.echo.xcast.receiver.discovery.DiscoveryServer
import com.echo.xcast.receiver.stream.XCastMediaBackend
import com.echo.xcast.receiver.stream.XCastSamples

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.LanEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class XCastListeningEndpoint(val address: String, val port: Int, val serviceName: String)

/** LAN control and screen/media-audio transport; the core owns all presentation resources. */
class XCastProtocolAdapter(
    private val scope: CoroutineScope,
    private val endpoint: Flow<LanEndpoint?>,
    private val deviceId: String,
    @Volatile private var deviceName: String,
    private val advertiser: XCastAdvertiser,
    private val log: LogSink = LogSink.NONE,
    private val bindSocket: (LanEndpoint, java.net.DatagramSocket) -> Unit = { _, _ -> },
    private val traceDirectory: java.io.File? = null,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
    private val videoQuality: () -> ReceiverVideoQuality = { ReceiverVideoQuality.NORMAL },
    private val videoPolicy: () -> ReceiverVideoPolicy = { ReceiverVideoPolicy(videoQuality()) },
    inputContext: android.content.Context? = null,
    private val videoAvailable: () -> Boolean = { true },
) : ProtocolAdapter {
    fun renameForNextStart(name: String) { deviceName = name }
    override val id = ProtocolId("xcast")
    private val inputRouter = inputContext?.let { XCastRemoteInput { com.echo.xcast.input.InputIdentity(it) } }
    val remoteInput: RemoteInputPort get() = inputRouter ?: RemoteInputPort.NONE
    private var singleInputTarget = false
    private var lastSnapshot = CastSnapshot()
    fun allowSingleSessionInput(allowed: Boolean) {
        if (singleInputTarget != allowed) {
            singleInputTarget = allowed
            inputRouter?.publish(if (allowed) lastSnapshot else CastSnapshot())
        }
    }
    private val status = MutableStateFlow(ReceiverState.STOPPED)
    override val receiverState = status.asStateFlow()
    private val published = MutableStateFlow<XCastListeningEndpoint?>(null)
    val listening = published.asStateFlow()
    private val mutex = Mutex()
    private var job: Job? = null
    private val registry = XCastSamples()
    val samples: SampleStreamResolver get() = registry
    private val connections = java.util.concurrent.ConcurrentHashMap<SourceId, () -> Unit>()

    override suspend fun start(sink: CommandSink) = mutex.withLock {
        if (job?.isActive == true) return@withLock
        status.value = ReceiverState.STARTING
        job = scope.launch(Dispatchers.IO) {
            endpoint.distinctUntilChanged().collectLatest { lan ->
                if (lan == null) {
                    published.value = null
                    status.value = ReceiverState.STOPPED
                } else {
                    var retryMs = 1_000L
                    val failures = mutableMapOf<String, Int>()
                    val nextFailureLogs = mutableMapOf<String, Long>()
                    while (currentCoroutineContext().isActive) {
                        try {
                            listen(lan, sink)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            status.value = ReceiverState.FAILED
                            val category = failure.javaClass.simpleName
                            failures[category] = (failures[category] ?: 0) + 1
                            val now = System.nanoTime() / 1_000_000
                            if (now >= (nextFailureLogs[category] ?: Long.MIN_VALUE)) {
                                log.write("XCast", "Discovery failed on ${lan.interfaceName}; retry in ${retryMs}ms failures=${failures[category]}", failure)
                                nextFailureLogs[category] = now + 30_000
                            }
                        }
                        delay(retryMs)
                        retryMs = (retryMs * 2).coerceAtMost(30_000)
                    }
                }
            }
        }
    }

    private suspend fun listen(lan: LanEndpoint, sink: CommandSink): Unit = coroutineScope {
        status.value = ReceiverState.STARTING
        val server = DiscoveryServer(lan.ipv4, deviceId, deviceName, media = ReceiverCodecCapabilities.query(), log = log,
            inputFactory = { connectionScope, identity -> inputRouter?.create(identity, lan.ipv4, connectionScope) },
            backendFactory = { connectionScope, identity, disconnect ->
                XCastMediaBackend(connectionScope, lan, identity, sink, registry, bindSocket, disconnect,
                    { source, close ->
                        if (close == null) connections.remove(source) else connections[source] = close
                        inputRouter?.bind(identity, if (close == null) null else source)
                    }, log, traceDirectory, diagnostics,
                    videoPolicy = videoPolicy(), videoAvailable = videoAvailable)
            })
        var registration: XCastRegistration? = null
        val serving = launch { server.serve() }
        try {
            // Manual LAN connection remains available when multicast discovery is unavailable.
            // Retrying advertisement must never retire healthy control/media connections.
            published.value = XCastListeningEndpoint(lan.ipv4, server.port, deviceName)
            status.value = ReceiverState.LISTENING
            log.write("XCast", "Listening ${lan.ipv4}:${server.port} as $deviceName; features=discovery,negotiation,videoMirror,playbackAudio,adaptiveBitrate,performanceTiers", null)
            var retryMs = 1_000L
            val failures = mutableMapOf<String, Int>()
            val nextFailureLogs = mutableMapOf<String, Long>()
            while (isActive) {
                try {
                    val activeRegistration = advertiser.register(lan, server.port, deviceId, deviceName)
                    registration = activeRegistration
                    val name = withTimeoutOrNull(8_000) { activeRegistration.registeredName.await() }
                        ?: error("UDP discovery startup timed out")
                    published.value = XCastListeningEndpoint(lan.ipv4, server.port, name)
                    log.write("XCast", "UDP discovery ready as $name", null)
                    activeRegistration.awaitFailure()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    val category = failure.javaClass.simpleName
                    failures[category] = (failures[category] ?: 0) + 1
                    val now = System.nanoTime() / 1_000_000
                    if (now >= (nextFailureLogs[category] ?: Long.MIN_VALUE)) {
                        log.write("XCast", "Advertisement unavailable; manual endpoint=${lan.ipv4}:${server.port}; retry in ${retryMs}ms failures=${failures[category]}", failure)
                        nextFailureLogs[category] = now + 30_000
                    }
                    registration?.close(); registration = null
                    delay(retryMs)
                    retryMs = (retryMs * 2).coerceAtMost(30_000)
                }
            }
        } finally {
            published.value = null
            withContext(NonCancellable) {
                try { registration?.close() } finally {
                    server.close()
                    serving.cancelAndJoin()
                }
            }
        }
    }

    override fun publish(snapshot: CastSnapshot) {
        lastSnapshot = snapshot
        inputRouter?.publish(if (singleInputTarget) snapshot else CastSnapshot())
        snapshot.sessions.values.filter { it.protocol == id && it.playback == PlaybackState.ERROR }
            .forEach { connections[it.source]?.invoke() }
    }
    override suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) { connections[target.owner.source]?.invoke() }
    override suspend fun disconnect(session: CastSession, reason: DisconnectReason) { connections[session.source]?.invoke() }
    override suspend fun abort(target: DisconnectTarget) { connections[target.owner.source]?.invoke() }

    override suspend fun stop() = mutex.withLock {
        status.value = ReceiverState.STOPPING
        job?.cancelAndJoin()
        job = null
        published.value = null
        status.value = ReceiverState.STOPPED
    }
}
