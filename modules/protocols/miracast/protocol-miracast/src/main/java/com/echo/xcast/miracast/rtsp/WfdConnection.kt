package com.echo.xcast.miracast.rtsp

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSeverity
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.record
import com.echo.xcast.miracast.MiracastStartup
import com.echo.xcast.miracast.sink.*
import com.echo.xcast.miracast.transport.ContainerRegistry
import com.echo.xcast.miracast.transport.RtpPacket
import com.echo.xcast.miracast.transport.AndroidRtpIngress
import java.net.InetAddress

internal class WfdConnection(
    private val local: InetAddress, private val remote: InetAddress, private val port: Int,
    private val label: String, val source: SourceId, private val sink: CommandSink,
    private val containers: ContainerRegistry, private val log: LogSink,
    private val startupId: StartupId? = null,
    private val startup: MiracastStartup = MiracastStartup(System.nanoTime() / 1_000_000),
    private val traceRtsp: Boolean = false,
    private val awaitAdmission: suspend () -> Unit = {},
    private val capabilityProfile: WfdCapabilityProfile = WfdCapabilityProfile.STANDARD,
    private val video: WfdVideoCapabilities = WfdVideoCapabilities(com.echo.xcast.miracast.rtsp.VideoQuality.NORMAL),
    extensions: SinkExtensions = SinkExtensions(),
    hdcpProvider: com.echo.xcast.miracast.hdcp.HdcpProvider = com.echo.xcast.miracast.hdcp.HdcpProvider.NONE,
    private val protectedSessions: java.util.concurrent.ConcurrentHashMap<MediaResourceId, com.echo.xcast.miracast.hdcp.HdcpReceiver>? = null,
    rtcpDiagnostics: () -> Boolean = { extensions.rtcpDiagnostics },
) : AutoCloseable {
    private val context get() = RequestContext(source = source, sourceLabel = label, sourceEpoch = 0,
        origin = CommandOrigin.REMOTE_PROTOCOL, startupId = startupId)
    private var stream: ContainerRegistry.Producer? = null
    @Volatile private var published: CastSession? = null
    private var playbackRevision = 0L
    fun publish(snapshot: CastSnapshot) { published = snapshot.sessions.values.firstOrNull { it.source == source } }
    suspend fun setPaused(value: Boolean) = runtime.setPaused(value)
    fun requestIdr() = runtime.requestIdr()
    val paused get() = runtime.playbackPaused
    private val runtime: SinkSession = SinkSession(local, remote, port, object : SinkHost {
        override val protectedPlaybackAvailable get() = protectedSessions != null
        override suspend fun reserveProtectedMedia(media: SinkMediaPort, protection: com.echo.xcast.miracast.hdcp.HdcpReceiver) {
            val id = checkNotNull(stream).id
            checkNotNull(protectedSessions)[id] = protection
            submit(CastCommand.SetMedia(MediaItem(MediaInput.ContainerStream(id, "video/mp2t", protectedContent = true), label, "video/mp2t", kind = MediaKind.MIRROR)))
        }
        override fun createMedia(requestKeyFrame: () -> Unit, recovery: (Boolean) -> Unit, diagnostic: (String) -> Unit): SinkMediaPort {
            val producer = containers.create(requestKeyFrame, recovery, diagnostic).also { stream = it }
            return object : SinkMediaPort {
                override val consumerReady get() = producer.consumerReady
                override val debugEnabled get() = producer.debugEnabled
                override var diagnosticLost: Long
                    get() = producer.diagnosticLost
                    set(value) { producer.diagnosticLost = value }
                override var diagnosticEpoch: Long
                    get() = producer.diagnosticEpoch
                    set(value) { producer.diagnosticEpoch = value }
                override fun offerPacket(packet: RtpPacket, receivedUs: Long) = producer.offerPacket(packet, receivedUs)
                override fun discontinuity(reason: SinkDiscontinuity) = producer.discontinuity(ContainerDiscontinuity.valueOf(reason.name))
                override fun discardDiagnostics() = producer.discardDiagnostics()
                override fun close() = producer.close()
            }
        }
        override suspend fun awaitAdmission() = awaitAdmission.invoke()
        override suspend fun reserveMedia(media: SinkMediaPort) {
            val dimensions = runtime.videoDimensions ?: (1920 to 1080)
            val limit = VideoFormatLimit(dimensions.first, dimensions.second, setOf(runtime.videoMime))
            submit(CastCommand.SetMedia(MediaItem(MediaInput.ContainerStream(checkNotNull(stream).id, "video/mp2t", videoLimit = limit), label, "video/mp2t", kind = MediaKind.MIRROR)))
        }
        override suspend fun progress(milestone: SinkMilestone, atMs: Long) {
            if (startupId != null) submit(CastCommand.StartupProgress(StartupMilestone.valueOf(milestone.name), atMs))
        }
        override suspend fun paused(value: Boolean) {
            val current = published ?: return
            submit(CastCommand.ObserveProtocol(current.mediaVersion, ProtocolPlayback(++playbackRevision,
                current.mediaVersion, 0, null, if (value) PlaybackState.PAUSED else PlaybackState.PLAYING,
                canPause = true, canSeek = false)))
        }
        override suspend fun ended(mediaSubmitted: Boolean) {
            stream?.id?.let { protectedSessions?.remove(it) }
            if (mediaSubmitted && startupId == null) sink.submit(CastCommand.EndSession, context)
        }
        private suspend fun submit(command: CastCommand) {
            val result = sink.submit(command, context)
            check(result == CommandResult.Accepted) { "Miracast core command rejected: $result" }
        }
    }, { message ->
        if (message.startsWith("event=session_timeout_disconnect ")) {
            log.record(LogSeverity.WARN, "XCastMiracast", "$message source=${source.value} session=${published?.id?.value ?: source.value}")
        } else log.write("XCastMiracast", "source=${source.value} $message", null)
    }, startup, traceRtsp, capabilityProfile, video, extensions, hdcpProvider,
        rtcpDiagnostics, AndroidRtpIngress.FACTORY)
    val input get() = runtime.uibc
    val videoDimensions get() = runtime.videoDimensions
    fun disableInput() = runtime.disableInput()
    val mediaSubmissionStarted get() = runtime.mediaSubmissionStarted
    fun teardown() = runtime.teardown()
    suspend fun run(): WfdConnectionResult = runtime.run()
    override fun close() = runtime.close()
}
