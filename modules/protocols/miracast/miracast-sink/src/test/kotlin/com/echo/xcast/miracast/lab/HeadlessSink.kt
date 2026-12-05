package com.echo.xcast.miracast.lab

import com.echo.xcast.media.ts.*
import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.sink.*
import com.echo.xcast.miracast.source.*
import com.echo.xcast.miracast.transport.RtpPacket
import com.echo.xcast.miracast.wire.ResolvedLink
import java.io.File
import java.net.InetAddress
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.system.exitProcess

/** Headless consumer verifies encoded samples; it deliberately makes no hardware playback claim. */
class HeadlessSink(private val output: File? = null, private val events: (TsEvent) -> Unit = {}) : SinkHost {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var bytes = 0L
    private val counts = mutableMapOf<Int, Long>()
    private var stream: java.io.OutputStream? = null
    private var closed = false
    private var sha: String? = null
    private val ready = AtomicBoolean()
    override fun createMedia(requestKeyFrame: () -> Unit, recovery: (Boolean) -> Unit, diagnostic: (String) -> Unit): SinkMediaPort {
        check(stream == null && !closed)
        stream = output?.outputStream()?.buffered()
        var videoPid = -1
        val demux = TsDemuxer { event ->
            synchronized(counts) {
                if (event is TsEvent.Format && event.value.mime == "video/avc") videoPid = event.value.pid
                if (event is TsEvent.Sample) {
                    counts[event.pid] = (counts[event.pid] ?: 0) + 1
                    if (event.pid == videoPid && event.keyFrame) recovery(false)
                } else if (event is TsEvent.Damage) recovery(true)
            }
            events(event)
        }
        return object : SinkMediaPort {
            override val consumerReady get() = ready.get()
            override var diagnosticLost = 0L
            override var diagnosticEpoch = 0L
            override fun offerPacket(packet: RtpPacket, receivedUs: Long) = synchronized(this@HeadlessSink) {
                if (closed) return@synchronized
                digest.update(packet.payload, packet.offset, packet.length); bytes += packet.length
                stream?.write(packet.payload, packet.offset, packet.length)
                demux.feed(packet.payload, receivedUs, packet.offset, packet.length)
            }
            override fun discontinuity(reason: SinkDiscontinuity) = synchronized(this@HeadlessSink) {
                if (!closed) demux.discontinuity(reason == SinkDiscontinuity.SOURCE_RESET)
            }
            override fun close() = synchronized(this@HeadlessSink) {
                if (!closed) { closed = true; demux.finish(); stream?.close(); sha = digest.digest().joinToString("") { "%02x".format(it) } }
                Unit
            }
        }
    }
    override suspend fun reserveMedia(media: SinkMediaPort) { ready.set(true) }
    @Synchronized fun report(): String = buildJsonObject {
        put("bytes", bytes); put("sha256", sha ?: "pending"); put("hardwareDecoded", false)
        put("samples", buildJsonObject { synchronized(counts) { counts.forEach { (pid, count) -> put(pid.toString(), count) } } })
    }.toString()
}
