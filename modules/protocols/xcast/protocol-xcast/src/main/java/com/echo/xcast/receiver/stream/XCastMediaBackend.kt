package com.echo.xcast.receiver.stream

import com.echo.xcast.receiver.control.NegotiationFailure
import com.echo.xcast.receiver.control.PreparedMedia
import com.echo.xcast.receiver.control.ReceiverCodecCapabilities
import com.echo.xcast.receiver.control.ReceiverMediaBackend
import com.echo.xcast.receiver.control.limitedTo
import com.echo.xcast.receiver.transport.UdpIngress
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.Rtcp
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportBudgetRequest
import com.echo.xcast.wire.adaptive.TransportHealth
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.IngressStatistics
import com.echo.xcast.wire.transport.PictureLoss
import com.echo.xcast.wire.transport.ReceiverFeedback
import com.echo.xcast.wire.transport.ShortFecReceiver
import com.echo.xcast.wire.transport.TransportTrace
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSeverity
import com.echo.xcast.common.record
import com.echo.xcast.common.TransportFaultWindow
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.LanEndpoint
import com.echo.xcast.wire.*
import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.Executors
import kotlinx.coroutines.*

/** Transport owns sockets/samples; BeginStartup and SetMedia acquire the existing shared renderer. */
internal class XCastMediaBackend(
    private val scope: CoroutineScope,
    private val lan: LanEndpoint,
    private val identity: String,
    private val sink: CommandSink,
    private val samples: XCastSamples,
    private val bind: (LanEndpoint, DatagramSocket) -> Unit,
    private val disconnect: () -> Unit,
    private val register: (SourceId, (() -> Unit)?) -> Unit,
    private val log: LogSink,
    private val traceDirectory: java.io.File? = null,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
    private val videoQuality: ReceiverVideoQuality = ReceiverVideoQuality.NORMAL,
    private val videoPolicy: ReceiverVideoPolicy = ReceiverVideoPolicy(videoQuality),
    private val videoAvailable: () -> Boolean = { true },
) : ReceiverMediaBackend {
    private var senderName = "XCast"
    override fun introduce(name: String) { senderName = name.ifBlank { "XCast" } }
    override val videoMirror = true
    override val busy get() = !videoAvailable()
    override val playbackAudio = true
    override val adaptiveBitrate = true
    override val performanceTiers = true
    override val realtimeV2 = true
    override val extensions = setOf("trackUpdates", "congestionFeedback", "shortFec", "burstTolerance", "fecControl", "adaptiveTransport", "extendedVideo")
    override fun capabilities(offered: MediaCapabilities?, fallback: MediaCapabilities): MediaCapabilities =
        (offered?.let { ReceiverCodecCapabilities.query(it.video) } ?: ReceiverCodecCapabilities.query()).limitedTo(videoPolicy)

    override suspend fun prepare(config: MediaConfig, peer: InetSocketAddress): PreparedMedia {
        val source = SourceId("xcast:${lan.networkId ?: lan.interfaceName}:$identity:${config.generation}")
        val context = RequestContext(source = source, sourceEpoch = 0, sourceLabel = senderName,
            origin = CommandOrigin.REMOTE_PROTOCOL, startupId = StartupId(source.value))
        val socket = DatagramSocket(null)
        var media: ActiveMedia? = null
        try {
            bind(lan, socket)
            // A complex screen IDR is a short burst; the OS default receive buffer can be <100KiB.
            // This is bounded transport capacity, not an extra presentation delay.
            socket.receiveBufferSize = 2 * 1024 * 1024
            socket.bind(InetSocketAddress(lan.ipv4, 0)); socket.connect(peer); socket.soTimeout = 10
            var feedback: Long
            do { feedback = SecureRandom().nextInt().toLong() and 0xffff_ffffL } while (feedback == 0L || feedback == config.video.ssrc || feedback == config.audio?.ssrc || feedback == config.fecSsrc)
            media = ActiveMedia(socket, feedback, config, context)
            register(source, disconnect)
            val nowMs = System.nanoTime() / 1_000_000
            accepted(sink.submit(CastCommand.BeginStartup(StartupRequest(requireNotNull(context.startupId), nowMs,
                RenderPreparationHint(RenderInputKind.SAMPLES, MediaKind.MIRROR, lan.networkId, SampleDelivery.IMMEDIATE),
                "xcast_config")), context))
            accepted(sink.submit(CastCommand.SetMedia(MediaItem(media.producer.input, senderName, config.video.mime, kind = MediaKind.MIRROR)), context))
            media.producer.readable.await()
            accepted(sink.submit(CastCommand.StartupProgress(StartupMilestone.PROTOCOL_READY, System.nanoTime() / 1_000_000), context))
            log.write("XCast", "session=$identity generation=${config.generation} READY udp=${socket.localPort} receiveBuffer=${socket.receiveBufferSize} ${config.video.width}x${config.video.height} fps=${config.video.fps} bitrate=${config.video.bitrate}", null)
            return media
        } catch (failure: Throwable) {
            withContext(NonCancellable) { if (media != null) media.retire() else socket.close() }
            throw failure
        }
    }
    private fun accepted(result: CommandResult) {
        if (result is CommandResult.Rejected) throw NegotiationFailure(if (result.reason == RejectReason.BUSY) "RESOURCE_EXHAUSTED" else "NOT_READY")
    }

    private inner class ActiveMedia(private val socket: DatagramSocket, override val feedbackSsrc: Long,
        private var config: MediaConfig, private val context: RequestContext) : PreparedMedia {
        override val udpPort = socket.localPort
        private val closed = AtomicBoolean()
        private val started = AtomicBoolean()
        private val idrNeeded = AtomicBoolean(true)
        private val transportLock = Any()
        private val transportFaults = TransportFaultWindow()
        private var fecRecovered = 0L
        private val adaptationDiagnostics = runCatching { Log.isLoggable("XCastAdapt", Log.DEBUG) }.getOrDefault(false)
        private val trace = if (runCatching { Log.isLoggable("XCastTrace", Log.DEBUG) }.getOrDefault(false)) TransportTrace("receive") else null
        val producer = samples.create(config, { idrNeeded.set(true) }, {
            log.write("XCast", "session=$identity generation=${config.generation} recovery exhausted", null)
            disconnect()
        })
        private var feedback = if (config.adaptiveBitrate) ReceiverFeedback(config, feedbackSsrc) else null
        private var transportProfile = TransportBudget.NORMAL
        private var transportRevision = 0
        private fun assembler() = VideoReassembler(config.video.ssrc,
            { producer.loss(System.nanoTime() / 1000) }, {
                producer.offer(it, System.nanoTime() / 1000)
                if (!producer.needsKeyFrame()) idrNeeded.set(false)
            }).apply {
            mime = config.video.mime
            recoveryEnabled = config.adaptiveBitrate
            fastStart = config.realtimeV2
            adaptiveTransport = config.adaptiveTransport
            transportBudget = transportProfile
            if (feedback != null) nack = { missing ->
                feedback?.recovery(System.nanoTime() / 1000, missing)?.let { socket.send(DatagramPacket(it, it.size)) }
            }
        }
        private var reassembler = assembler()
        @Volatile private var transportDiagnostic: TransportDiagnosticSample? = null
        private val diagnosticHandle = diagnostics.transport(producer.input.resource) {
            if (closed.get()) null else transportDiagnostic
        }
        private fun adaptationLog(message: () -> String) {
            if (diagnostics.enabled) diagnostics.log("XCastAdapt", message) else Log.i("XCastAdapt", message())
        }
        private var fec = if (config.shortFec && !config.fecControl) ShortFecReceiver(config.video.ssrc, config.fecSsrc) else null
        private var fecRevision = 0
        override fun transportBudget(request: TransportBudgetRequest) = synchronized(transportLock) {
            check(started.get() && !closed.get() && config.adaptiveTransport && request.generation == config.generation)
            require(request.revision >= transportRevision)
            if (request.revision == transportRevision) require(request.budget == transportProfile)
            else {
                transportRevision = request.revision; transportProfile = request.budget
                reassembler.transportBudget = transportProfile; producer.transportBudget(transportProfile)
                log.write("XCast", "transportBudget=$request", null)
            }
        }
        override fun fecState(state: FecState) = synchronized(transportLock) {
            check(started.get() && !closed.get() && config.fecControl && state.generation == config.generation)
            require(state.revision >= fecRevision)
            if (state.revision == fecRevision) require(state.enabled == (fec != null))
            else {
                fecRevision = state.revision
                fec = if (state.enabled) ShortFecReceiver(config.video.ssrc, config.fecSsrc) else null
                log.write("XCast", "fecState=$state sourceCache=${if (fec == null) "off" else "ready"}", null)
            }
        }
        override fun update(config: MediaConfig) = synchronized(transportLock) {
            check(started.get() && !closed.get())
            config.validateUpdate(this.config)
            val videoChanged = config.video != this.config.video
            producer.update(config)
            this.config = config
            transportDiagnostic = null
            feedback = if (config.adaptiveBitrate) ReceiverFeedback(config, feedbackSsrc) else null
            transportRevision = 0
            fecRevision = 0
            if (config.fecControl) fec = null
            if (videoChanged) {
                reassembler.close(); reassembler = assembler(); idrNeeded.set(true)
                fec = if (config.shortFec && !config.fecControl) ShortFecReceiver(config.video.ssrc, config.fecSsrc) else null
            }
            log.write("XCast", "session=$identity TRACKS_READY generation=${config.generation} videoChanged=$videoChanged audioSsrc=${config.audio?.ssrc} udp=$udpPort " +
                "format=${config.video.width}x${config.video.height}@${config.video.fps} bitrate=${config.video.bitrate}", null)
        }
        private val ingress = UdpIngress(socket)
        private val ingressStats = IngressStatistics()
        private val mediaDispatcher = Executors.newSingleThreadExecutor { work ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
                work.run()
            }, "XCastUdpProcess").apply { isDaemon = true }
        }.asCoroutineDispatcher()
        private val io = scope.launch(mediaDispatcher) {
            val bytes = ByteArray(VideoRtp.MAX_DATAGRAM + 1)
            var lastPliUs = Long.MIN_VALUE / 2
            var reportUs = 0L
            var feedbackUs = 0L
            var adaptationLogUs = 0L
            var diagnosticDecodePeakUs = 0L
            var diagnosticReceivePeakUs = 0L
            var maintenanceUs = 0L
            var diagnosticAtUs = 0L
            var peerReached = false
            log.write("XCast", "session=$identity ingress=${ingress.mode} batch=16 capacity=512", null)
            try {
                while (isActive && !closed.get()) {
                    val batch = ingress.poll()
                    if (batch != null) try {
                        val batchAt = if (trace != null) System.nanoTime() / 1000 else 0L
                        val cpuAt = if (trace != null) android.os.Debug.threadCpuTimeNanos() else 0L
                        var feedbackWork = 0L; var assemblyWork = 0L; var fecWork = 0L
                        for (index in 0 until batch.count) {
                            val offset = index * UdpIngress.FIELDS
                            val size = batch.metadata[offset].toInt()
                            // Oversized/truncated datagrams are rejected in their entirety.
                            if (size !in 1..VideoRtp.MAX_DATAGRAM) continue
                            batch.data.position(index * UdpIngress.STRIDE); batch.data.get(bytes, 0, size)
                            val arrival = batch.metadata[offset + 1]
                            val readAt = batch.metadata[offset + 2]
                            synchronized(transportLock) { if (started.get()) {
                                val now = System.nanoTime() / 1000
                                ingressStats.packet(arrival, readAt, now, batch.metadata[offset + 3], batch.metadata[offset + 4] == 1L)
                                // Only reply after the sender establishes its outgoing flow.
                                if (size >= 12) peerReached = true
                                if (Rtcp.isRtcp(bytes, size)) feedback?.receive(bytes, size, arrival)
                                else if (size >= 2 && bytes[1].toInt() and 127 == 99) {
                                    feedback?.fec(bytes, size, arrival)
                                    fec?.repair(bytes, size, now)?.forEach { fecRecovered++; reassembler.receive(it, it.size, now) }
                                } else if (size >= 2 && bytes[1].toInt() and 127 in 97..98) {
                                    AudioRtp.parse(bytes, size)?.let { feedback?.audio(it, size, arrival); producer.offerAudio(it, arrival) }
                                } else VideoRtp.parseView(bytes, size)?.let { packet ->
                                    val feedbackAt = if (trace != null) System.nanoTime() / 1000 else 0L
                                    feedback?.video(packet, size, arrival)
                                    val assemblyAt = if (trace != null) System.nanoTime() / 1000 else 0L
                                    reassembler.receive(packet, arrival)
                                    val fecAt = if (trace != null) System.nanoTime() / 1000 else 0L
                                    fec?.source(packet, now)?.forEach { fecRecovered++; reassembler.receive(it, it.size, now) }
                                    if (trace != null) {
                                        feedbackWork += assemblyAt - feedbackAt; assemblyWork += fecAt - assemblyAt
                                        fecWork += System.nanoTime() / 1000 - fecAt
                                    }
                                }
                            } }
                            trace?.packet(4, bytes, size, readAt, System.nanoTime() / 1000)
                        }
                        trace?.record(5, batchAt, System.nanoTime() / 1000,
                            (android.os.Debug.threadCpuTimeNanos() - cpuAt) / 1000,
                            batch.count.toLong(), feedbackWork, assemblyWork, fecWork)
                    } finally { ingress.release(batch) }
                    val now = System.nanoTime() / 1000
                    if (now < maintenanceUs) continue
                    maintenanceUs = now + 5_000
                    synchronized(transportLock) { if (started.get() && peerReached) {
                        if (diagnostics.enabled && now >= diagnosticAtUs) {
                            transportDiagnostic = TransportDiagnosticSample(config.generation.toLong(),
                                reassembler.deliveredBytes, reassembler.unrecoveredPackets, DiagnosticLossScope.VIDEO_RTP, now / 1000)
                            diagnosticAtUs = now + 500_000
                        }
                        feedback?.congestion(now)?.let { socket.send(DatagramPacket(it, it.size)) }
                        // Already-received tail packets must be processed before timing out an AU.
                        reassembler.tick(minOf(now, ingress.oldestArrivalUs() ?: now)); producer.tick(now)
                        if (producer.hasDecoded()) reassembler.decoded()
                        if (feedback != null && now >= feedbackUs) {
                            val stats = producer.snapshot(now)
                            if (adaptationDiagnostics || diagnostics.enabled) {
                                diagnosticDecodePeakUs = maxOf(diagnosticDecodePeakUs, stats.decodeAgeUs)
                                diagnosticReceivePeakUs = maxOf(diagnosticReceivePeakUs, stats.receiveAgeUs)
                                if (now >= adaptationLogUs) {
                                    adaptationLogUs = now + 2_000_000
                                    adaptationLog { "event=receiver_sample session=$identity ssrc=${config.video.ssrc} generation=${config.generation} sampleUs=$now " +
                                        "format=${config.video.width}x${config.video.height}@${config.video.fps} budget=$transportProfile " +
                                        "playbackWindowMs=${stats.windowMs} decodedDelta=${stats.decoded} presentedDelta=${stats.presented} hasDecoded=${stats.hasDecoded} " +
                                        "decodeQueueUs=${stats.decodeAgeUs} decodePeak2Us=$diagnosticDecodePeakUs receiveQueueUs=${stats.receiveAgeUs} receivePeak2Us=$diagnosticReceivePeakUs " +
                                        "assemblyQueueUs=${reassembler.queueAgeUs(now)} assemblyP95Us=${reassembler.assemblyP95Us(now)} " +
                                        "rtp=${reassembler.received} au=${reassembler.delivered} loss=${reassembler.losses} expired=${reassembler.expired} " +
                                        "gaps=${reassembler.gaps} late=${reassembler.latePackets} grace=${reassembler.graceFrames} lastLoss=${reassembler.lastLoss} " +
                                        "pending=${ingress.pendingPackets} socketDrops=${ingressStats.totalDrops} ${producer.diagnostic()}" }
                                    diagnosticDecodePeakUs = 0; diagnosticReceivePeakUs = 0
                                }
                            }
                            if (stats.decoded > 0) reassembler.decoded()
                            feedback?.report(now, reassembler.expired, maxOf(stats.receiveAgeUs, reassembler.queueAgeUs(now)),
                                stats.decodeAgeUs, stats.decoded, stats.presented, stats.windowMs, ingressStats.snapshot(),
                                if (config.adaptiveTransport) producer.transportCounters().let { (rejects, recoveries) ->
                                    TransportHealth(transportRevision, transportProfile, reassembler.assemblyP95Us(now),
                                        reassembler.latePackets, reassembler.expired, reassembler.gaps, rejects, recoveries, reassembler.graceFrames)
                                } else null)?.let {
                                socket.send(DatagramPacket(it, it.size))
                                producer.acknowledgeFeedback(); ingressStats.reported()
                            }
                            feedbackUs = now + 100_000
                        }
                        if (now >= reportUs) {
                            val total = reassembler.unrecoveredPackets + reassembler.reorderedPackets +
                                reassembler.duplicateBufferedPackets + reassembler.pastSequencePackets +
                                reassembler.losses + ingressStats.totalDrops + fecRecovered
                            transportFaults.sample(now, total)?.let {
                                reportTransport(it)
                                ingressStats.resetPeaks()
                            }
                            reportUs = now + 500_000
                        }
                        if (idrNeeded.get() && now - lastPliUs >= 500_000) {
                            val pli = if (feedback != null) feedback?.recovery(now, pli = true)
                                else PictureLoss.encode(feedbackSsrc, config.video.ssrc)
                            if (pli != null) {
                                idrNeeded.set(false); lastPliUs = now
                                socket.send(DatagramPacket(pli, pli.size))
                            }
                        }
                    } }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!closed.get()) { log.record(LogSeverity.ERROR, "XCast", "event=transport_failed stage=udp session=$identity", failure); disconnect() } }
            finally {
                synchronized(transportLock) { reportTransport("closed"); reassembler.close(); fec = null }
                ingress.close()
                // Export in the same non-cancellable block as joining the reader. Returning
                // to a cancelled media dispatcher before export would lose the entire trace.
                withContext(NonCancellable + Dispatchers.IO) {
                    ingress.join()
                    runCatching { trace?.dump(archive = { name, bytes ->
                        traceDirectory?.let { java.io.File(it, name).writeBytes(bytes) }
                    }) { Log.i("XCastTrace", it) } }.onFailure { Log.w("XCastTrace", "Trace export failed", it) }
                }
            }
        }
        // Diagnostic snapshots are built only after the reporting gate, independently of RTCP feedback.
        private fun reportTransport(reason: String) {
            log.record(if (reason == "first" || reason == "ongoing") LogSeverity.WARN else LogSeverity.INFO,
                "XCast", "event=transport_health role=receiver session=$identity generation=${config.generation} report=$reason " +
                "missingPackets=${reassembler.unrecoveredPackets} reordered=${reassembler.reorderedPackets} " +
                "bufferedDuplicates=${reassembler.duplicateBufferedPackets} pastSequence=${reassembler.pastSequencePackets} fecRecovered=$fecRecovered " +
                "rtp=${reassembler.received} au=${reassembler.delivered} loss=${reassembler.losses} expired=${reassembler.expired} " +
                "gaps=${reassembler.gaps} late=${reassembler.latePackets} grace=${reassembler.graceFrames} budget=$transportProfile lastLoss=${reassembler.lastLoss} fecActive=${fec != null} " +
                "ingress=${ingress.mode} kernelPeakUs=${ingressStats.kernelPeakUs} applicationPeakUs=${ingressStats.applicationPeakUs} " +
                "pending=${ingress.pendingPackets} socketDrops=${ingressStats.totalDrops} ${producer.diagnostic()}", null)
        }
        init { io.invokeOnCompletion { ingress.close(); mediaDispatcher.close() } }
        override fun start() { check(!closed.get()); started.set(true) }
        override fun close() {
            if (closed.compareAndSet(false, true)) { diagnosticHandle.close(); ingress.close(); producer.close(); socket.close(); io.cancel() }
        }
        override suspend fun retire() {
            close()
            withContext(NonCancellable) {
                io.join()
                withContext(Dispatchers.IO) { ingress.join() }
                sink.submit(CastCommand.EndSession, context)
                producer.retired.await()
                register(context.source, null)
            }
        }
    }
}
