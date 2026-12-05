package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.transport.ContainerRegistry
import com.echo.xcast.miracast.rtsp.VideoQuality
import java.net.InetAddress
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow

/** Cast composition for an explicit IP. No P2P platform or topology resolver is constructed. */
class IpMiracastReceiver(private val local: InetAddress, private val remote: InetAddress,
    private val port: Int = 7236, private val label: String = "Miracast IP",
    private val log: LogSink = LogSink.NONE,
    private val extensions: com.echo.xcast.miracast.sink.SinkExtensions = com.echo.xcast.miracast.sink.SinkExtensions(),
    private val hdcpProvider: com.echo.xcast.miracast.hdcp.HdcpProvider = com.echo.xcast.miracast.hdcp.HdcpProvider.NONE,
    debugDiagnostics: DiagnosticsSink = DiagnosticsSink.NONE) : ProtocolAdapter {
    override val id = ProtocolId("miracast-ip")
    override val receiverState = MutableStateFlow(ReceiverState.STOPPED)
    val containers = ContainerRegistry().apply { diagnostics = debugDiagnostics }
    val protectedSessions = java.util.concurrent.ConcurrentHashMap<MediaResourceId, com.echo.xcast.miracast.hdcp.HdcpReceiver>()
    private var job: Job? = null
    @Volatile private var admissionReady: CompletableDeferred<Unit>? = null
    @Volatile private var connection: WfdConnection? = null
    @Volatile private var snapshot = CastSnapshot()
    override val controls = ProtocolControlPort { session, command ->
        val current = connection
        if (snapshot.sessions[session.id]?.controlTarget() != session.controlTarget() || current == null)
            CommandResult.Rejected(RejectReason.EXPIRED, "IP session changed")
        else if (command !in listOf(CastCommand.Play, CastCommand.Pause))
            CommandResult.Rejected(RejectReason.UNSUPPORTED, "Miracast has no seek timeline")
        else { current.setPaused(command == CastCommand.Pause); CommandResult.Accepted }
    }
    fun requestIdr(target: ControlTarget): Boolean {
        if (snapshot.sessions[target.sessionId]?.controlTarget() != target) return false
        val current = connection ?: return false
        current.requestIdr(); return true
    }
    private var inputLease: MiracastInputLease? = null
    val remoteInput = object : RemoteInputPort {
        override fun available(target: ControlTarget): Boolean = extensions.uibc &&
            snapshot.sessions[target.sessionId]?.controlTarget() == target &&
            connection?.input?.let { it.connected && it.capabilities.available } == true
        @Synchronized override fun open(target: ControlTarget): RemoteInputLease? {
            inputLease?.close()
            if (!available(target)) return null
            val current = connection ?: return null
            if (!current.input.activate()) return null
            return MiracastInputLease(current.input, { current.videoDimensions }) {
                connection === current && available(target)
            }.also { inputLease = it }
        }
    }
    override suspend fun start(sink: CommandSink) {
        check(job == null); require(port in 1..65535)
        receiverState.value = ReceiverState.STARTING
        val source = SourceId("miracast-ip:${UUID.randomUUID()}")
        val startupId = StartupId(source.value)
        val context = RequestContext(source = source, sourceLabel = label, sourceEpoch = 0,
            origin = CommandOrigin.REMOTE_PROTOCOL, startupId = startupId)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        job = scope.coroutineContext[Job]
        val ready = CompletableDeferred<Unit>().also { admissionReady = it }
        scope.launch {
            // Cast publishes LISTENING after adapter.start returns. Submitting before that
            // races the composition root's lifecycle commit and is rejected as NOT_RUNNING.
            ready.await()
            val startup = MiracastStartup(System.nanoTime() / 1_000_000,
                diagnostic = { log.write("XCastMiracastIP", it, null) })
            try {
                coroutineScope {
                    val admission = async {
                        val result = sink.submit(CastCommand.BeginStartup(StartupRequest(startupId, startup.startedAtMs,
                            RenderPreparationHint(RenderInputKind.CONTAINER, MediaKind.MIRROR), "direct_ip", timeoutPolicy = startup.policy)), context)
                        check(result == CommandResult.Accepted) { "IP session admission rejected: $result" }
                    }
                    val current = WfdConnection(local, remote, port, label, source, sink, containers, log, startupId, startup,
                        traceRtsp = true, awaitAdmission = { admission.await() },
                        video = WfdVideoCapabilities(VideoQuality.NORMAL, ::supportsWfdVideo), extensions = extensions,
                        hdcpProvider = hdcpProvider, protectedSessions = protectedSessions).also { connection = it }
                    receiverState.value = ReceiverState.LISTENING
                    try {
                        val result = current.run()
                        if (result is WfdConnectionResult.RetryableFailure) throw result.cause
                    } finally { current.close(); admission.cancel() }
                }
                receiverState.value = ReceiverState.STOPPED
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                receiverState.value = ReceiverState.FAILED
                log.write("XCastMiracastIP", "IP session failed", failure)
                withContext(NonCancellable) { withTimeoutOrNull(2000) { sink.submit(CastCommand.AbortStartup(failure.message.orEmpty()), context) } }
            } finally {
                connection?.close(); connection = null
                withContext(NonCancellable) { withTimeoutOrNull(2000) { sink.submit(CastCommand.EndSession, context) } }
            }
        }
        receiverState.value = ReceiverState.LISTENING
    }
    override fun publish(snapshot: CastSnapshot) {
        this.snapshot = snapshot
        connection?.publish(snapshot)
        if (snapshot.running && snapshot.protocols[id] == ReceiverState.LISTENING) admissionReady?.complete(Unit)
        if (snapshot.sessions.values.any { it.protocol == id && it.playback == PlaybackState.ERROR }) connection?.teardown()
    }
    override suspend fun disconnect(session: CastSession, reason: DisconnectReason) { if (reason != DisconnectReason.REMOTE) connection?.teardown() }
    override suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) { connection?.teardown() }
    override suspend fun abort(target: DisconnectTarget) { connection?.close() }
    override suspend fun stop() {
        inputLease?.close(); inputLease = null
        receiverState.value = ReceiverState.STOPPING
        connection?.close(); job?.cancelAndJoin(); job = null; connection = null
        admissionReady = null
        receiverState.value = ReceiverState.STOPPED
    }
}
