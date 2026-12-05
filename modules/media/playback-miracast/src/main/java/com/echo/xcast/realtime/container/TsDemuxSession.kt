package com.echo.xcast.realtime.container

import com.echo.xcast.realtime.diagnostics.LatencyWindow
import com.echo.xcast.realtime.video.VideoContinuity

import com.echo.xcast.api.*
import com.echo.xcast.media.ts.TsDemuxer
import com.echo.xcast.media.ts.TsEvent
import com.echo.xcast.media.ts.PesPayloadProcessor
import com.echo.xcast.media.ts.PayloadProcessingState
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

/** Cast lease/queue adapter. All TS parsing belongs to the platform-independent media-ts module. */
internal class TsDemuxSession(private val container: ContainerStreamLease,
    private val sourceReset: () -> Unit = {}, private val processor: PesPayloadProcessor? = null,
    private val videoLimit: VideoFormatLimit = VideoFormatLimit(),
    private val diagnostic: (String) -> Unit = {}) : AutoCloseable {
    val samples = ExtractedSamples(container::requestKeyFrame, recovery = container::setVideoRecoveryNeeded,
        diagnostic = diagnostic, awaitInitialVideo = true).apply { onVideoFrameDecoded = container::onVideoFrameDecoded }
    val firstDataAtMs = CompletableDeferred<Long>()
    private val closed = AtomicBoolean()
    private var resetting = false
    private var damageCount = 0L
    private var nextDamageReportUs = 0L
    private val mediaPids = mutableMapOf<Int, Long>()
    private val demux = TsDemuxer(null, processor?.let { it::process }) { event -> when (event) {
        is TsEvent.Format -> {
            val format = event.value
            val video = format.mime in listOf("video/avc", "video/hevc")
            val trackId = if (video) 1L else 2L // stable leases; a PMT may reuse the other track's old PID
            mediaPids[format.pid] = trackId
            val track = MediaTrack(format.mime, if (video) 90_000 else format.sampleRate, width = format.width, height = format.height,
                sampleRate = format.sampleRate, channels = format.channels, bitDepth = if (video) 0 else 16,
                codecSpecificData = format.csd.map(::CodecConfig), frameRate = format.frameRate?.toInt() ?: 0)
            require(!video || VideoContinuity.isSupported(track)) { "WFD video outside hardware playback policy" }
            check(!video || videoLimit.accepts(track)) { "Video format exceeds negotiated input bounds" }
            samples.track(trackId).format(track)
            diagnostic("TS format pid=${format.pid} track=$trackId mime=${format.mime} size=${format.width}x${format.height} fps=${format.frameRate}")
        }
        is TsEvent.Sample -> mediaPids[event.pid]?.let { samples.track(it).offer(event.bytes, event.ptsUs ?: -1L, event.keyFrame, event.receivedUs) }
        is TsEvent.Damage -> if (!resetting) {
            damageCount++
            val now = System.nanoTime() / 1000
            if (now >= nextDamageReportUs) {
                // Include failures before the first format; there is no track queue
                // to report them yet. Bound diagnostics during repeated bad input.
                nextDamageReportUs = now + 3_000_000
                diagnostic("TS damage pid=${event.pid} reason=${event.reason} count=$damageCount knownTracks=${mediaPids.size}")
            }
            val pid = event.pid
            if (pid == null) samples.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
            else mediaPids[pid]?.let {
                samples.track(it).discontinuity(soft = !event.reason.startsWith("PMT_"), reason = event.reason)
                if (event.reason == "PMT_REMOVED_TRACK") mediaPids.remove(pid)
            }
        }
    } }
    fun run() {
        val buffer = ByteBuffer.allocate(65535)
        var epoch = 0L
        var maxWorkUs = 0L
        var processingState: PayloadProcessingState? = null
        var acceptAfterUs = Long.MIN_VALUE
        val started = System.nanoTime()
        var reportAt = started
        var reportChunks = 0L
        var reportBytes = 0L
        var reportWorkUs = 0L
        val inputAge = LatencyWindow()
        val work = LatencyWindow()
        var firstData = true
        try {
            while (!closed.get()) {
                val next = processor?.state // also propagates authentication loss on transport silence
                if (next != processingState) {
                    if (processingState != null) {
                        // Hard boundary flushes complete video AND audio queues/decoder epochs.
                        samples.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
                        resetting = true
                        try { demux.discontinuity(); sourceReset() } finally { resetting = false }
                        acceptAfterUs = System.nanoTime() / 1000
                        if (next?.ready == true) container.requestKeyFrame()
                    }
                    processingState = next
                }
                when (val result = container.read(buffer, 20)) {
                is ContainerReadResult.Data -> {
                    if (next?.ready == false || result.receivedTimeUs < acceptAfterUs) continue
                    if (firstData) {
                        firstData = false
                        if (firstDataAtMs.complete(System.nanoTime() / 1_000_000)) diagnostic("startup stage=first_ts")
                    }
                    check(result.size == buffer.remaining())
                    val changed = epoch != 0L && (epoch != result.epoch || result.discontinuity) || result.discontinuity && result.reason != null
                    epoch = result.epoch
                    if (changed) {
                        if (result.reason == ContainerDiscontinuity.SOURCE_RESET) sourceReset()
                        samples.discontinuity(result.reason)
                        resetting = true
                        try {
                            val sourceChanged = result.reason == ContainerDiscontinuity.SOURCE_RESET
                            demux.discontinuity(sourceChanged)
                            if (sourceChanged) mediaPids.clear()
                        } finally { resetting = false }
                    }
                    val at = System.nanoTime()
                    inputAge.add(at / 1000 - result.receivedTimeUs)
                    demux.feed(buffer.array(), result.receivedTimeUs, buffer.position(), buffer.remaining())
                    val end = System.nanoTime()
                    val workUs = (end - at) / 1000
                    if (at - started < 5_000_000_000L) maxWorkUs = maxOf(maxWorkUs, workUs)
                    work.add(workUs); reportChunks++; reportBytes += result.size; reportWorkUs += workUs
                    if (end - reportAt >= 10_000_000_000L) {
                        diagnostic("TS throughput windowUs=${(end - reportAt) / 1000} chunks=$reportChunks bytes=$reportBytes " +
                            "feedWallUs=$reportWorkUs inputAgeUs=[${inputAge.summary()}] feedUs=[${work.summary()}]")
                        reportAt = end; reportChunks = 0; reportBytes = 0; reportWorkUs = 0
                    }
                }
                ContainerReadResult.Closed -> { demux.finish(); return }
                ContainerReadResult.Timeout -> Unit
                is ContainerReadResult.Error -> error(result.detail)
                is ContainerReadResult.BufferTooSmall -> error("Container packet exceeds bound")
                }
            }
        } finally {
            diagnostic("TS startup extractorWorkMaxUs=$maxWorkUs implementation=kotlin report=closed")
            firstDataAtMs.completeExceptionally(IOException("TS stream ended before first data"))
        }
    }
    override fun close() { if (closed.compareAndSet(false, true)) {
        firstDataAtMs.completeExceptionally(IOException("TS stream closed")); container.close(); samples.close(); processor?.close()
    } }
}
