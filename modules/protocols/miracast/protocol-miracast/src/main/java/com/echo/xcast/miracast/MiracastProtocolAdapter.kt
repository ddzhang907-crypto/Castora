package com.echo.xcast.miracast

import android.content.Context
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.miracast.platform.*
import com.echo.xcast.miracast.rtsp.WfdConnection
import com.echo.xcast.miracast.rtsp.WfdConnectionResult
import com.echo.xcast.miracast.rtsp.WfdCapabilityProfile
import com.echo.xcast.miracast.rtsp.WfdVideoCapabilities
import com.echo.xcast.miracast.transport.ContainerRegistry
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*

/** Receiver actor serializes topology; independent children own each source's wire lifecycle. */
class MiracastProtocolAdapter internal constructor(
    private val platform: P2pPlatform, private val name: String, private val log: LogSink,
    private val capacity: StateFlow<RenderCapacity>,
    neighborReader: NeighborReader = ProcessNeighborReader(),
    addressSnapshots: NeighborSnapshots = SharedNeighborSnapshots(neighborReader, log = log),
    debugDiagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
    private val videoQuality: () -> ReceiverVideoQuality = { ReceiverVideoQuality.NORMAL },
    private val extensions: () -> com.echo.xcast.miracast.sink.SinkExtensions = { com.echo.xcast.miracast.sink.SinkExtensions() },
    private val hdcpProvider: com.echo.xcast.miracast.hdcp.HdcpProvider = com.echo.xcast.miracast.hdcp.HdcpProvider.NONE,
    private val videoSupported: (Int, Int, Int) -> Boolean = { _, _, _ -> true },
    private val videoPolicy: () -> ReceiverVideoPolicy = { ReceiverVideoPolicy(videoQuality()) },
    private val codecSupported: (String, Int, Int, Int, Int) -> Boolean = { _, _, _, _, _ -> false },
) : ProtocolAdapter {
    constructor(context: Context, name: String, capacity: StateFlow<RenderCapacity>, log: LogSink = LogSink.NONE,
        debugDiagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
        videoQuality: () -> ReceiverVideoQuality = { ReceiverVideoQuality.NORMAL },
        extensions: () -> com.echo.xcast.miracast.sink.SinkExtensions = { com.echo.xcast.miracast.sink.SinkExtensions() },
        hdcpProvider: com.echo.xcast.miracast.hdcp.HdcpProvider = com.echo.xcast.miracast.hdcp.HdcpProvider.NONE,
        videoPolicy: () -> ReceiverVideoPolicy = { ReceiverVideoPolicy(videoQuality()) },
        takeOverExistingGroup: Boolean = true) :
        this(AndroidP2pPlatform(context, log, takeOverExistingGroup), name, log, capacity,
            addressSnapshots = ParallelNeighborSnapshots(log = log), debugDiagnostics = debugDiagnostics,
            videoQuality = videoQuality, extensions = extensions, hdcpProvider = hdcpProvider, videoSupported = ::supportsWfdVideo, videoPolicy = videoPolicy, codecSupported = ::supportsWfdCodec)
    val protectedSessions = java.util.concurrent.ConcurrentHashMap<MediaResourceId, com.echo.xcast.miracast.hdcp.HdcpReceiver>()
    @Volatile private var snapshot = CastSnapshot()
    private var inputLease: MiracastInputLease? = null
    fun disableInput() { inputLease?.close(); peers.values.forEach { it.connection?.disableInput() } }
    val remoteInput = object : RemoteInputPort {
        override fun observeAvailability(target: ControlTarget): Flow<Boolean> {
            val session = snapshot.sessions[target.sessionId] ?: return flowOf(false)
            val input = peers[session.source]?.connection?.input ?: return flowOf(false)
            return input.available.map { it && available(target) }.distinctUntilChanged()
        }
        override fun available(target: ControlTarget): Boolean {
            val session = snapshot.sessions[target.sessionId] ?: return false
            return extensions().uibc && session.controlTarget() == target &&
                peers[session.source]?.connection?.input?.available?.value == true
        }
        @Synchronized override fun open(target: ControlTarget): RemoteInputLease? {
            inputLease?.close()
            if (!available(target)) return null
            val session = snapshot.sessions[target.sessionId] ?: return null
            val connection = peers[session.source]?.connection ?: return null
            if (!connection.input.activate()) return null
            return MiracastInputLease(connection.input, { connection.videoDimensions }) {
                extensions().uibc && snapshot.sessions[target.sessionId]?.controlTarget() == target &&
                    peers[session.source]?.connection === connection
            }.also { inputLease = it }
        }
    }
    override val id = ProtocolId("miracast")
    override val controls = ProtocolControlPort { session, command ->
        val current = snapshot.sessions[session.id]
        val connection = peers[session.source]?.connection
        if (current?.controlTarget() != session.controlTarget() || connection == null)
            CommandResult.Rejected(RejectReason.EXPIRED, "Miracast session changed")
        else if (command !in listOf(CastCommand.Play, CastCommand.Pause))
            CommandResult.Rejected(RejectReason.UNSUPPORTED, "Miracast has no seek timeline")
        else { connection.setPaused(command == CastCommand.Pause); CommandResult.Accepted }
    }
    fun requestIdr(target: ControlTarget): Boolean {
        val session = snapshot.sessions[target.sessionId]?.takeIf { it.controlTarget() == target } ?: return false
        val connection = peers[session.source]?.connection ?: return false
        connection.requestIdr(); return true
    }
    private val health = MutableStateFlow(ReceiverState.STOPPED)
    override val receiverState = health.asStateFlow()
    private val diagnostics = MutableStateFlow<String?>(null)
    val diagnostic = diagnostics.asStateFlow()
    val containers = ContainerRegistry().apply { diagnostics = debugDiagnostics }
    private sealed interface Event {
        data class Topology(val state: P2pState) : Event
        data class Ended(val source: SourceId, val failure: String?) : Event
        data class Disconnect(val source: SourceId) : Event
        data object Capacity : Event
    }
    private data class Peer(val device: P2pPeer, val source: SourceId, val group: P2pGroupKey, val job: Job,
        @Volatile var connection: WfdConnection? = null, @Volatile var forcedRemoval: Boolean = false)
    private var scope: CoroutineScope? = null
    @Volatile private var events: Channel<Event>? = null
    private val peers = java.util.concurrent.ConcurrentHashMap<SourceId, Peer>()
    private val addresses = P2pAddressResolver(platform.state, addressSnapshots,
        log = log, dhcpReader = DnsmasqLeaseReader(), earlyExactIp = BuildConfig.EARLY_IP)

    override suspend fun start(sink: CommandSink) {
        check(scope == null)
        health.value = ReceiverState.STARTING; diagnostics.value = null
        try {
            platform.start(name)
            platform.available(capacity.value.videoAvailable)
            log.write("XCastMiracast", "P2P receiver ready interface=${platform.state.value.group?.interfaceName}", null)
            val current = CoroutineScope(SupervisorJob() + Dispatchers.Default).also { scope = it }
            val mailbox = Channel<Event>(64).also { events = it }
            val failed = mutableMapOf<String, P2pPeer>()
            health.value = ReceiverState.LISTENING
            current.launch {
                var lastAvailable: Boolean? = null
                var groupKey: P2pGroupKey? = null
                try { for (event in mailbox) {
                    when (event) {
                        is Event.Topology -> {
                            if (health.value == ReceiverState.STOPPING) continue
                            // Platform cleanup can publish several physical observations while this
                            // actor is suspended; do not admit peers from an already obsolete list.
                            if (event.state != platform.state.value) continue
                            val group = event.state.group
                            // Retire old sockets/leases before admitting any source in a replacement group.
                            if (groupKey != group?.key || event.state.failure != null) {
                                val retired = peers.values.toTypedArray()
                                retired.forEach { it.connection?.close(); it.job.cancel() }
                                retired.forEach { it.job.join() }
                                peers.clear(); failed.clear()
                                groupKey = group?.key
                            }
                            if (event.state.failure != null) {
                                diagnostics.value = event.state.failure; health.value = ReceiverState.FAILED
                                peers.values.forEach { it.connection?.close(); it.job.cancel() }
                                platform.available(false)
                                continue
                            }
                            if (group == null) {
                                peers.values.forEach { it.connection?.close(); it.job.cancel() }
                                continue
                            }
                            val present = group.peers.map { it.address }.toSet()
                            failed.keys.retainAll(present)
                            // A new physical presence may reuse the same device address in a retained group.
                            failed.entries.removeAll { (_, retired) -> !group.isCurrentPeer(group.key, retired) }
                            peers.values.filter { it.device.address !in present }.forEach { it.connection?.close(); it.job.cancel() }
                            for (device in group.peers) {
                                if (device.address in failed || peers.values.any { it.device.address == device.address }) continue
                                if (peers.size >= MAX_SOURCES || !capacity.value.videoAvailable) {
                                    sink.reportCapacityExceeded()
                                    failed[device.address] = device; runCatching { platform.remove(device) }; continue
                                }
                                val source = SourceId("miracast:${UUID.randomUUID()}")
                                val startupId = StartupId(source.value)
                                val joinedAt = device.connectedAtMs ?: System.nanoTime() / 1_000_000
                                val startup = MiracastStartup(joinedAt, diagnostic = {
                                    log.write("XCastMiracast", "source=${source.value} $it", null)
                                }, tcpPolicy = TcpConnectPolicy.valueOf(BuildConfig.TCP_POLICY))
                                startup.stage("p2p_${device.observation}", joinedAt)
                                startup.stage("peer_confirmed")
                                val context = RequestContext(source = source, sourceLabel = device.label, sourceEpoch = 0,
                                    origin = CommandOrigin.REMOTE_PROTOCOL, startupId = startupId)
                                log.write("XCastMiracast", "source=${source.value} P2P joined; resolving IPv4 interface=${group.interfaceName}", null)
                                log.write("XCastMiracast", "source=${source.value} startup config earlyIp=${BuildConfig.EARLY_IP} " +
                                    "tcp=${BuildConfig.TCP_POLICY} capabilities=${BuildConfig.CAPABILITIES} rtspWire=full handshakeTiming=${BuildConfig.TRACE_RTSP}", null)
                                val job = current.launch(start = CoroutineStart.LAZY) {
                                    var detail: String? = null
                                    try {
                                        coroutineScope {
                                            val admission = async {
                                                startup.stage("admission_requested")
                                                val result = sink.submit(CastCommand.BeginStartup(StartupRequest(startupId, joinedAt,
                                                    RenderPreparationHint(RenderInputKind.CONTAINER, MediaKind.MIRROR),
                                                    "p2p_${device.observation}", timeoutPolicy = startup.policy)), context)
                                                check(result == CommandResult.Accepted) { "Miracast startup rejected: $result" }
                                                startup.stage("admission_accepted")
                                            }
                                            try {
                                                addresses.connect(source.value, group, device.address, joinedAt, startup) { candidate, latestPeer ->
                                                    val connection = WfdConnection(group.localAddress, candidate.entry.ip, latestPeer.rtspPort,
                                                        latestPeer.label, source, sink, containers, log, startupId, startup,
                                                        traceRtsp = BuildConfig.TRACE_RTSP, awaitAdmission = { admission.await() },
                                                        capabilityProfile = WfdCapabilityProfile.valueOf(BuildConfig.CAPABILITIES),
                                                        video = videoPolicy().let { policy -> WfdVideoCapabilities(
                                                            com.echo.xcast.miracast.rtsp.VideoQuality.valueOf(policy.quality.name), videoSupported,
                                                            policy.hevcEnabled, policy.uhdEnabled, codecSupported) },
                                                        extensions = extensions(), hdcpProvider = hdcpProvider, protectedSessions = protectedSessions, rtcpDiagnostics = { extensions().rtcpDiagnostics })
                                                    peers[source]?.connection = connection
                                                    try {
                                                        when (val result = connection.run()) {
                                                            WfdConnectionResult.Finished -> null
                                                            is WfdConnectionResult.RetryableFailure -> result.cause
                                                        }
                                                    } finally {
                                                        connection.close()
                                                        peers[source]?.connection = null
                                                    }
                                                }
                                            } finally {
                                                // A peer can leave while the UI command is still pending.
                                                // Do not keep this source alive waiting for admission.
                                                admission.cancel()
                                            }
                                        }
                                    } catch (timeout: TimeoutCancellationException) {
                                        detail = "Miracast address/control connection timed out"
                                        log.write("XCastMiracast", "source=${source.value} $detail", timeout)
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (failure: Exception) {
                                        detail = failure.message ?: "Miracast connection failed"
                                        log.write("XCastMiracast", "source=${source.value} failed: $detail", failure)
                                    } finally {
                                        startup.report(detail ?: "closed", force = true)
                                        withContext(NonCancellable) {
                                            withTimeoutOrNull(2000) {
                                                if (detail != null) sink.submit(CastCommand.AbortStartup(detail), context)
                                                sink.submit(CastCommand.EndSession, context)
                                            }
                                            withTimeoutOrNull(1000) { runCatching { mailbox.send(Event.Ended(source, detail)) } }
                                        }
                                    }
                                }
                                peers[source] = Peer(device, source, group.key, job); job.start()
                            }
                        }
                        is Event.Ended -> peers.remove(event.source)?.let {
                            log.write("XCastMiracast", "source=${event.source.value} ended reason=${event.failure ?: "disconnected"}", null)
                            if (platform.state.value.group?.key != it.group) return@let
                            failed[it.device.address] = it.device
                            event.failure?.let { detail -> diagnostics.value = detail }
                            when (platform.releasePeer(it.device, it.group,
                                graceful = event.failure == null && !it.forcedRemoval,
                                canReset = peers.isEmpty() && health.value == ReceiverState.LISTENING,
                                retiredPeers = failed.values.toList(), name = name)) {
                                P2pPeerRelease.DEPARTED, P2pPeerRelease.OBSOLETE -> {
                                    failed -= it.device.address
                                    log.write("XCastMiracast", "source=${event.source.value} P2P peer departed or replaced; preserving receiver group", null)
                                    // The same phone may have rejoined while its previous task retired.
                                    mailbox.trySend(Event.Topology(platform.state.value))
                                }
                                P2pPeerRelease.REBUILT -> {
                                    log.write("XCastMiracast", "P2P peer remained connected; rebuilt idle receiver group", null)
                                    lastAvailable = null
                                }
                                P2pPeerRelease.RETAINED -> log.write("XCastMiracast", "P2P physical removal deferred; preserving receiver group", null)
                                P2pPeerRelease.REMOVED -> Unit
                            }
                        }
                        is Event.Disconnect -> peers[event.source]?.let(::disconnectPeer)
                        Event.Capacity -> Unit
                    }
                    if (health.value == ReceiverState.LISTENING && peers.isEmpty() &&
                        platform.state.value.pendingChannelChange && platform.state.value.group?.peers?.isEmpty() == true) {
                        if (platform.applyPendingChannelIfIdle()) lastAvailable = null
                    }
                    val available = health.value == ReceiverState.LISTENING && peers.size < MAX_SOURCES && capacity.value.videoAvailable
                    if (lastAvailable != available) {
                        runCatching { platform.available(available) }.onFailure {
                            diagnostics.value = it.message; health.value = ReceiverState.FAILED
                        }
                        lastAvailable = available
                    }
                } } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    diagnostics.value = failure.message; health.value = ReceiverState.FAILED
                    log.write("XCastMiracast", "P2P receiver failed", failure)
                    peers.values.forEach { it.connection?.close(); it.job.cancel() }
                    runCatching { platform.available(false) }
                }
            }
            current.launch { platform.state.collect { mailbox.send(Event.Topology(it)) } }
            current.launch { capacity.map { it.videoAvailable }.distinctUntilChanged().collect { mailbox.send(Event.Capacity) } }
        } catch (failure: Exception) { health.value = ReceiverState.FAILED; diagnostics.value = failure.message; throw failure }
    }
    override fun publish(snapshot: CastSnapshot) {
        this.snapshot = snapshot
        peers.values.forEach { it.connection?.publish(snapshot) }
        inputLease?.takeIf { !it.valid }?.close()
        snapshot.sessions.values.filter { it.protocol == id && it.playback == PlaybackState.ERROR }.forEach { peers[it.source]?.connection?.teardown() }
    }
    override suspend fun disconnect(session: CastSession, reason: DisconnectReason) {
        if (reason != DisconnectReason.REMOTE) events?.send(Event.Disconnect(session.source))
    }
    override suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) {
        val peer = peers[target.owner.source] ?: return
        log.write("XCastMiracast", "source=${target.owner.source.value} disconnect requested reason=$reason " +
            "session=${target.sessionId.value} playback=${target.session?.playback} error=${target.session?.error}", null)
        disconnectPeer(peer)
        peer.job.join()
    }
    override suspend fun abort(target: DisconnectTarget) {
        peers[target.owner.source]?.let { it.forcedRemoval = true; it.connection?.close(); it.job.cancel() }
    }
    override suspend fun stop() {
        health.value = ReceiverState.STOPPING
        val active = scope; scope = null
        // Withdraw availability without tearing down P2P while RTSP still owns a close window.
        runCatching { platform.available(false) }
        // An Ended event can remove the last peer while shutdown is taking its snapshot.
        val retiring = peers.values.toTypedArray()
        retiring.forEach(::disconnectPeer)
        withTimeoutOrNull(1500) { retiring.forEach { it.job.join() } }
        retiring.forEach { it.connection?.close(); it.job.cancel() }
        active?.coroutineContext?.get(Job)?.cancelAndJoin()
        peers.clear(); events?.close(); events = null
        platform.stop(); health.value = ReceiverState.STOPPED
    }
    private fun disconnectPeer(peer: Peer) {
        val connection = peer.connection
        if (connection != null) connection.teardown()
        else { peer.forcedRemoval = true; peer.job.cancel() }
    }
    companion object { const val MAX_SOURCES = 9 }
}
