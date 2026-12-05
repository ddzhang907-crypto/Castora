package com.echo.xcast.miracast.source

import com.echo.xcast.miracast.wire.ResolvedLink
import com.echo.xcast.miracast.wire.UibcInputHandler
import com.echo.xcast.miracast.wire.RtspWireTrace
import com.echo.xcast.miracast.hdcp.*
import java.net.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

/** Production IP session, shared by P2P, explicit-IP Android hosts and the JVM lab. */
class SourceSession(private val config: SourceConfig, private val producerFactory: suspend () -> MediaProducer,
    private val log: (String, String) -> Unit = { _, _ -> },
    val state: MutableStateFlow<SourceState> = MutableStateFlow(SourceState()),
    private val linkAlive: suspend () -> Boolean = { true },
    private val disconnectLink: suspend () -> Unit = { error("No P2P link belongs to a direct IP session") },
    private val inputHandler: UibcInputHandler = UibcInputHandler.NONE,
    private val hdcpProvider: HdcpProvider = HdcpProvider.NONE) {
    private val stopping = AtomicBoolean()
    @Volatile var terminationReason: String = ""; private set
    private val inputRevoked = AtomicBoolean()
    private val detailedRtcp = AtomicBoolean(config.rtcpDiagnostics)
    private data class PlaybackCommand(val paused: Boolean, val done: CompletableDeferred<Unit>)
    private val playbackCommands = Channel<PlaybackCommand>(8)
    suspend fun setPaused(paused: Boolean) {
        check(state.value.stage in listOf(Stage.SENDING, Stage.PAUSED) && !stopping.get()) { "No active playback" }
        val command = PlaybackCommand(paused, CompletableDeferred())
        check(playbackCommands.trySend(command).isSuccess) { "Playback command queue full" }
        withTimeout(6000) { command.done.await() }
    }
    fun setRtcpDiagnostics(value: Boolean) { detailedRtcp.set(value) }
    @Volatile private var input: SourceUibc? = null
    @Volatile private var mediaJob: Job? = null
    fun disableInput() { inputRevoked.set(true); input?.close() }
    fun stop() { stopping.set(true); mediaJob?.cancel() }
    suspend fun run(link: ResolvedLink, id: String = UUID.randomUUID().toString()) =
        run(link.local, id, link.rtspPort, link.mtu) { it == link.peer }
    suspend fun run(local: InetAddress, id: String, port: Int = 7236, mtu: Int = 1500, acceptPeer: suspend (InetAddress) -> Boolean) {
        if (config.hdcp) check(hdcpProvider.capability(HdcpRole.TX).available) { hdcpProvider.capability(HdcpRole.TX).reason }
        delay(config.faults.listenDelayMs.toLong())
        ServerSocket().use { server ->
            server.reuseAddress = true; server.soTimeout = 200
            server.bind(InetSocketAddress(local, port), 1)
            state.value = SourceState(Stage.LISTENING, "${local.hostAddress}:$port", id)
            log("rtsp_listening", state.value.detail)
            val deadline = monotonicUs() + 90_000_000
            var nextLinkCheck = 0L
            while (currentCoroutineContext().isActive && !stopping.get()) {
                check(monotonicUs() < deadline) { "Sink did not connect to RTSP within 90 seconds" }
                if (monotonicUs() >= nextLinkCheck) {
                    check(linkAlive()) { "P2P link lost while waiting for RTSP" }
                    nextLinkCheck = monotonicUs() + 500_000
                }
                val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                if (!acceptPeer(socket.inetAddress)) { socket.close(); continue }
                socket.use { control(it, mtu, id) }
                return
            }
        }
    }
    private data class Write(val message: RtspMessage, val bytes: ByteArray, val done: CompletableDeferred<Unit>)
    private suspend fun control(socket: Socket, mtu: Int, id: String) = coroutineScope {
        socket.soTimeout = 50; socket.tcpNoDelay = true
        val udp = SourceUdp.bind(socket.localAddress)
        val uibc = if (config.uibc && !inputRevoked.get() && config.source != MediaSource.RECORDING && inputHandler.capabilities.available)
            runCatching { SourceUibc(socket.localAddress, socket.inetAddress, inputHandler, log) }.onFailure {
                log("uibc_unavailable", it.message.orEmpty())
            }.getOrNull() else null
        input = uibc
        if (inputRevoked.get()) uibc?.close()
        val uibcJob = uibc?.let { launch { it.run() } }
        var protection: HdcpTransmitter? = null
        val session = WfdSourceSession(socket.localAddress.hostAddress!!, id, config, udp.ports,
            uibc?.capabilities ?: com.echo.xcast.miracast.wire.UibcCapabilities.NONE)
        val framer = RtspFramer()
        val wireTrace = RtspWireTrace(RtspWireTrace.Role.SOURCE, { log("rtsp_wire", it) }, id)
        val writes = Channel<Write>(8)
        val prepared = Channel<Unit>(1)
        var producer: MediaProducer? = null
        var preparing: Job? = null
        var producing: Job? = null
        var sending: Job? = null
        var transport: MediaTransport? = null
        var lastWrite: CompletableDeferred<Unit>? = null
        var closed: String? = null
        var startedAt = 0L
        var idrJob: Job? = null
        var playbackCommand: PlaybackCommand? = null
        val writer = launch(Dispatchers.IO) {
            for (write in writes) {
                val watchdog = launch(Dispatchers.Default) { delay(5000); socket.close() }
                val batch = mutableListOf(write)
                try {
                    if (config.faults.rtspCoalesceMs > 0) {
                        delay(config.faults.rtspCoalesceMs.toLong())
                        while (batch.size < 8) batch += writes.tryReceive().getOrNull() ?: break
                    }
                    val fragment = config.faults.rtspFragmentBytes
                    if (fragment > 0) {
                        var offset = 0
                        while (offset < write.bytes.size) {
                            val count = minOf(fragment, write.bytes.size - offset)
                            socket.getOutputStream().write(write.bytes, offset, count); offset += count
                            delay(2)
                        }
                    } else socket.getOutputStream().write(batch.fold(byteArrayOf()) { a, item -> a + item.bytes })
                    batch.forEach {
                        wireTrace.sent(it.message, it.bytes)
                        it.done.complete(Unit)
                    }
                } catch (failure: Exception) { batch.forEach { it.done.completeExceptionally(failure) }; throw failure }
                finally { watchdog.cancel() }
            }
        }
        val topology = launch {
            var misses = 0
            while (isActive) {
                delay(500)
                if (linkAlive()) misses = 0 else if (++misses >= 2) error("P2P link lost or replaced")
            }
        }
        suspend fun effects(effects: List<WfdSourceSession.Effect>) {
            for (effect in effects) when (effect) {
                is WfdSourceSession.Effect.Send -> {
                    val bytes = effect.message.encode()
                    val done = CompletableDeferred<Unit>(); lastWrite = done
                    check(writes.trySend(Write(effect.message, bytes, done)).isSuccess) { "RTSP writer queue full" }
                }
                WfdSourceSession.Effect.Prepare -> {
                    preparing = launch(Dispatchers.IO) {
                        delay(config.faults.capabilityDelayMs.toLong())
                        val media = producerFactory()
                        producer = media
                        media.prepare()
                        media.preparedMedia.validate(config)
                        log("media_verified", media.preparedMedia.toString())
                        if (config.hdcp) {
                            val tx = hdcpProvider.transmitter(socket.localAddress, socket.inetAddress).also { protection = it }
                            val guard = launch(Dispatchers.Default) { delay(10_000); tx.close() }
                            try {
                                runInterruptible { tx.authenticate(checkNotNull(session.hdcpPort)) }; HdcpNegotiation.requireAuthenticated(tx)
                                log("hdcp_authenticated", "keyEpoch=${tx.status.keyEpoch}")
                            }
                            finally { guard.cancel() }
                        }
                        prepared.send(Unit)
                    }
                }
                is WfdSourceSession.Effect.UibcSelected -> uibc?.select(effect.value)
                is WfdSourceSession.Effect.UibcEnabled -> uibc?.enable(effect.enabled)
                is WfdSourceSession.Effect.Transport -> {
                    transport = MediaTransport(udp, socket.inetAddress, effect.rtp to effect.rtcp, config, mtu,
                        { producer?.requestIdr() }, log, producer is RawTsProducer, protection, detailedRtcp::get)
                    log("transport_ready", "local=${udp.ports} remote=${effect.rtp}/${effect.rtcp}")
                }
                WfdSourceSession.Effect.Play -> {
                    withTimeout(5000) { lastWrite?.await() }
                    val media = checkNotNull(producer); val target = checkNotNull(transport)
                    target.pause(false); media.requestIdr(); media.pause(false); uibc?.playing(true)
                    if (producing == null) {
                        startedAt = monotonicUs()
                        sending = launch(Dispatchers.IO) { target.run() }.also { mediaJob = it; if (stopping.get()) it.cancel() }
                        producing = launch(Dispatchers.IO) {
                            if (media is RawTsProducer) { media.runTs(target::offerTs); target.finishInput() }
                            else media.run(target::offer)
                        }
                    }
                    state.value = SourceState(Stage.SENDING, "${config.source} / ${config.video} / ${config.audio}", id)
                    log("playback_state", "SENDING")
                }
                WfdSourceSession.Effect.Pause -> {
                    producer?.pause(true); transport?.pause(true); uibc?.playing(false)
                    state.value = state.value.copy(stage = Stage.PAUSED)
                    log("playback_state", "PAUSED")
                }
                WfdSourceSession.Effect.RequestIdr -> {
                    log("idr_received", "delayMs=${config.faults.idrDelayMs} ignored=${config.faults.ignoreIdr}")
                    if (!config.faults.ignoreIdr && idrJob?.isActive != true) idrJob = launch {
                        delay(config.faults.idrDelayMs.toLong()); producer?.requestIdr()
                    }
                }
                is WfdSourceSession.Effect.Close -> { sending?.cancel(); closed = effect.reason }
            }
        }
        try {
            state.value = SourceState(Stage.NEGOTIATING, socket.inetAddress.hostAddress.orEmpty(), id)
            effects(session.start(monotonicUs() / 1000))
            val input = socket.getInputStream()
            val bytes = ByteArray(8192)
            while (isActive && closed == null) {
                val nowMs = monotonicUs() / 1000
                if (stopping.get()) effects(session.stop(nowMs))
                if (!stopping.get()) {
                    if (playbackCommand == null) playbackCommands.tryReceive().getOrNull()?.let {
                        playbackCommand = it
                        effects(session.setPaused(it.paused, nowMs))
                    }
                    playbackCommand?.let {
                        if (session.phase == if (it.paused) WfdSourceSession.Phase.PAUSED else WfdSourceSession.Phase.PLAYING) {
                            it.done.complete(Unit); playbackCommand = null
                        }
                    }
                }
                if (transport?.drained?.isCompleted == true && !stopping.get()) {
                    delay(250)
                    stopping.set(true)
                    log("recording_drained", "closing completed recording session")
                    effects(session.stop(monotonicUs() / 1000))
                }
                if (prepared.tryReceive().isSuccess) effects(session.prepared(nowMs))
                if (startedAt > 0 && config.faults.disconnectAtMs > 0 && (monotonicUs() - startedAt) / 1000 >= config.faults.disconnectAtMs) {
                    log("fault_disconnect", "closing RTSP without TEARDOWN"); closed = "injected_disconnect"; break
                }
                if (startedAt > 0 && config.faults.groupDisconnectAtMs > 0 && (monotonicUs() - startedAt) / 1000 >= config.faults.groupDisconnectAtMs) {
                    log("fault_group_disconnect", "removing the owned P2P group")
                    topology.cancelAndJoin(); disconnectLink(); closed = "injected_group_disconnect"; break
                }
                try {
                    val count = input.read(bytes)
                    if (count < 0) {
                        if (!stopping.get() && session.phase !in listOf(WfdSourceSession.Phase.CLOSING, WfdSourceSession.Phase.CLOSED))
                            throw java.io.EOFException("RTSP peer closed without TEARDOWN")
                        closed = "peer_eof"; break
                    }
                    // Trace each complete frame, even when TCP splits UTF-8 or coalesces messages.
                    framer.feed(bytes, count, wireTrace::received)
                        .forEach { effects(session.receive(it, monotonicUs() / 1000)) }
                } catch (_: SocketTimeoutException) { }
                effects(session.tick(monotonicUs() / 1000))
            }
            withTimeoutOrNull(1000) { lastWrite?.await() }
            log("control_closed", closed.orEmpty())
            terminationReason = closed.orEmpty()
            if (closed?.contains("timeout") == true) error(closed)
        } finally {
            withContext(NonCancellable) {
                playbackCommand?.done?.completeExceptionally(IllegalStateException("Session closed"))
                while (true) (playbackCommands.tryReceive().getOrNull() ?: break).done.completeExceptionally(IllegalStateException("Session closed"))
                playbackCommands.close()
                sending?.cancel()
                if (withTimeoutOrNull(1000) { sending?.join(); true } != true) { udp.close(); sending?.join() }
                mediaJob = null
                preparing?.cancel()
                uibc?.close(); uibcJob?.cancelAndJoin(); input = null; protection?.close()
                topology.cancelAndJoin(); idrJob?.cancelAndJoin()
                preparing?.cancelAndJoin(); protection?.close(); producing?.cancelAndJoin()
                socket.close(); writes.close(); writer.cancelAndJoin(); prepared.close()
                producer?.close(); udp.close()
            }
        }
    }
}
