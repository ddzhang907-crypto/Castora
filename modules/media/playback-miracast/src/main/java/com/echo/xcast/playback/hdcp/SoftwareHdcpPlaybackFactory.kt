package com.echo.xcast.playback.hdcp

import com.echo.xcast.realtime.ContainerPlaybackFactory
import com.echo.xcast.realtime.ContainerProcessing
import com.echo.xcast.realtime.RealtimeOptions

import android.content.Context
import android.os.Build
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.ui.api.*
import com.echo.xcast.media.ts.*
import com.echo.xcast.miracast.hdcp.*
import com.echo.xcast.miracast.wire.HdcpPes
import com.echo.xcast.realtime.*
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope

/** Explicit software path: plaintext stays in this process's ordinary decoder queues, not a TEE. */
class SoftwareHdcpPlaybackFactory(containers: ContainerStreamResolver,
    private val receivers: (MediaResourceId) -> HdcpReceiver?, scope: CoroutineScope,
    focus: AudioFocusPort? = null, log: LogSink = LogSink.NONE,
    diagnostics: DiagnosticsSink = DiagnosticsSink.NONE) : RenderFactory, SessionSurfaceFactory {
    private val active = ConcurrentHashMap.newKeySet<SessionId>()
    private val delegate = ContainerPlaybackFactory(containers, scope, log = log, audioFocus = focus, diagnostics = diagnostics,
        videoSurface = RealtimeOptions.VideoSurface.SURFACE, contentDetection = false, secureSurface = true,
        processing = object : ContainerProcessing {
            override fun accepts(input: MediaInput.ContainerStream) = input.protectedContent && receivers(input.resource) is SoftwareHdcpReceiver
            override fun open(input: MediaInput.ContainerStream): PesPayloadProcessor = HdcpPayloadProcessor(
                receivers(input.resource) as? SoftwareHdcpReceiver ?: throw HdcpException("Expired software HDCP media lease"))
        })
    override fun capabilities(media: MediaItem) = if (Build.VERSION.SDK_INT >= 26) delegate.capabilities(media) else null
    override fun canCreate(sessionId: SessionId, media: MediaItem) = active.isEmpty()
    override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession {
        require(capabilities(media) != null)
        synchronized(active) {
            if (active.isNotEmpty()) throw RenderCapacityExceeded()
            active.add(sessionId)
        }
        val session = try { delegate.create(sessionId, media, events) }
        catch (failure: Exception) { active.remove(sessionId); throw failure }
        return object : RenderSession by session {
            override fun close() { session.closeWhenReleased { active.remove(sessionId) } }
            override fun closeWhenReleased(released: () -> Unit) {
                session.closeWhenReleased { active.remove(sessionId); released() }
            }
        }
    }
    override fun create(context: Context, scope: CoroutineScope) = delegate.create(context, scope)
}

internal class HdcpPayloadProcessor(private val receiver: SoftwareHdcpReceiver) : PesPayloadProcessor {
    private var epoch = -1L
    private var renewalAt = 0L
    @Volatile private var closed = false
    override val state: PayloadProcessingState get() {
        if (closed) throw HdcpException("HDCP playback closed")
        val status = receiver.status
        if (status.state in listOf(HdcpState.FAILED, HdcpState.CLOSED)) throw HdcpException("HDCP authentication lost")
        if (status.state == HdcpState.AUTHENTICATED && !status.ready) throw HdcpException("HDCP 2.2 required")
        if (!status.ready) {
            val now = System.nanoTime()
            if (renewalAt == 0L) renewalAt = now
            if (now - renewalAt >= 10_000_000_000L) throw HdcpException("HDCP renewal timed out")
        } else renewalAt = 0
        epoch = status.keyEpoch
        return PayloadProcessingState(epoch, status.ready)
    }
    override fun process(packet: PesPacket): ByteArray? {
        val before = receiver.status
        if (!before.ready || before.keyEpoch != epoch) return null
        if (!HdcpPes.registered(packet.programDescriptors)) throw HdcpException("Missing HDCP PMT registration")
        val result = try {
            val metadata = packet.privateData
            if (metadata == null) packet.payload // legal clear PES inside a negotiated protected program
            else {
                val (stream, input) = HdcpPes.decode(metadata)
                receiver.decrypt(stream, input, packet.payload, epoch)
            }
        } catch (failure: Exception) {
            val after = receiver.status
            if (after.state == HdcpState.RENEWING || after.keyEpoch != epoch) return null
            throw HdcpException("HDCP PES rejected", failure)
        }
        return if (receiver.status == before) result else null
    }
    override fun close() { closed = true } // Sink owns the authentication session, not the borrowed player.
}
