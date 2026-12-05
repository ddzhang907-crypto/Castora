package com.echo.xcast.receiver.stream

import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.AudioSampleQueue
import com.echo.xcast.wire.transport.AvcNals
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoSampleQueue
import com.echo.xcast.wire.transport.unwrapRtp

import com.echo.xcast.api.*
import com.echo.xcast.wire.*
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.io.encoding.Base64

/** A stable resource across negotiated track updates; revoked resources can never be reopened. */
internal class XCastSamples : SampleStreamResolver {
    data class FeedbackSnapshot(val receiveAgeUs: Long, val decodeAgeUs: Long, val decoded: Long,
        val presented: Long, val windowMs: Long, val hasDecoded: Boolean)
    private val streams = ConcurrentHashMap<MediaResourceId, Producer>()
    fun create(config: MediaConfig, requestIdr: () -> Unit, fatal: () -> Unit): Producer =
        Producer(config, requestIdr, fatal).also { streams[it.resource] = it }
    override fun open(resource: MediaResourceId, trackId: Long): SampleStreamLease =
        requireNotNull(streams[resource]) { "Retired XCast stream" }.open(trackId)
    override fun tracks(resource: MediaResourceId) = requireNotNull(streams[resource]).descriptions.asStateFlow()

    inner class Producer(private var config: MediaConfig, private val requestIdr: () -> Unit, private val fatal: () -> Unit) : AutoCloseable {
        val resource = MediaResourceId("xcast:${UUID.randomUUID()}")
        private fun videoTrack(config: MediaConfig) = MediaTrack(config.video.mime, 90_000, formatGeneration = config.generation.toLong(),
            width = config.video.width, height = config.video.height, frameRate = config.video.fps,
            codecSpecificData = if (config.video.mime == "video/hevc") listOf(CodecConfig(AvcNals.annexB(
                listOf(requireNotNull(config.video.vps), config.video.sps, config.video.pps).map { Base64.decode(it) })))
            else listOf(config.video.sps, config.video.pps).map { CodecConfig(AvcNals.annexB(listOf(Base64.decode(it)))) })
        private fun soundTrack(config: MediaConfig) = config.audio?.let {
            MediaTrack(it.codec.mime, 48_000, id = 2, formatGeneration = config.generation.toLong(),
                sampleRate = 48_000, channels = 2, bitDepth = 16,
                codecSpecificData = listOf(CodecConfig(Base64.decode(it.asc))))
        }
        var track = videoTrack(config)
            private set
        var audioTrack = soundTrack(config)
            private set
        val descriptions = MutableStateFlow(listOfNotNull(track, audioTrack))
        val input = MediaInput.SampleStream(resource, descriptions.value, SampleDelivery.IMMEDIATE,
            audioBuffering = if (config.adaptiveTransport) AudioBuffering.BURST_TOLERANT
                else if (config.realtimeV2) AudioBuffering.ULTRA_LOW_LATENCY else AudioBuffering.INTERACTIVE, boundedAvSync = false, timebase = SampleTimebase.COMMON_SOURCE,
            prepareVideoOnFormat = true)
        val readable = CompletableDeferred<Unit>()
        val retired = CompletableDeferred<Unit>()
        private val lock = Object()
        private var budget = TransportBudget.NORMAL
        private fun videoQueue(config: MediaConfig) = VideoSampleQueue(requestIdr, fatal,
            disconnectOnRecoveryFailure = !config.realtimeV2, burstTolerance = config.burstTolerance,
            adaptiveTransport = config.adaptiveTransport).also { it.transportBudget = budget }
        private var queue = videoQueue(config)
        fun transportBudget(value: TransportBudget) = synchronized(lock) { budget = value; queue.transportBudget = value }
        fun transportCounters() = synchronized(lock) { queue.admissionRejects to queue.drops }
        private val feedback = AtomicReference<SamplePlaybackFeedback?>()
        private var playback: SamplePlaybackFeedback? = null
        private var reportedPlayback: SamplePlaybackFeedback? = null
        private var sampledPlayback: SamplePlaybackFeedback? = null
        fun snapshot(nowUs: Long): FeedbackSnapshot = synchronized(lock) {
            drainFeedback(nowUs)
            val current = playback?.takeIf { it.streamEpoch == queue.currentEpoch }
            val stats = current?.statistics
            val previous = reportedPlayback?.takeIf { it.streamEpoch == current?.streamEpoch }?.statistics
            sampledPlayback = current
            val fresh = stats != null && stats != previous && nowUs - stats.sampledAtUs in 0..1_000_000
            FeedbackSnapshot(queue.ageUs(nowUs), if (fresh) stats!!.decodeQueueAgeUs else 0,
                if (fresh) (stats!!.decodedFrames - (previous?.decodedFrames ?: 0)).coerceAtLeast(0) else 0,
                if (fresh) (stats!!.presentedFrames - (previous?.presentedFrames ?: 0)).coerceAtLeast(0) else 0,
                if (fresh) previous?.let { (stats!!.sampledAtUs - it.sampledAtUs) / 1000 }?.coerceIn(1, 1000) ?: 500 else 0,
                queue.hasDecoded)
        }
        fun acknowledgeFeedback() = synchronized(lock) { reportedPlayback = sampledPlayback }
        fun hasDecoded() = synchronized(lock) { queue.hasDecoded }
        fun needsKeyFrame() = synchronized(lock) { queue.needsKeyFrame }
        private var opened = false
        private var audioOpened = false
        private var leases = 0
        private var closed = false
        private var timestamp = config.video.rtpTimestampBase
        private var audio = config.audio?.let { AudioSampleQueue(it.ssrc, it.codec, config.adaptiveTransport) }
        private var audioTimestamp = config.audio?.rtpTimestampBase ?: 0
        fun update(next: MediaConfig) = synchronized(lock) {
            check(!closed)
            next.validateUpdate(config)
            if (next.video != config.video) {
                queue.clear(); queue = videoQueue(next)
                track = videoTrack(next); timestamp = next.video.rtpTimestampBase
                feedback.set(null); playback = null; reportedPlayback = null; sampledPlayback = null
            }
            if (next.audio != config.audio) {
                audio?.clear(); audio = next.audio?.let { AudioSampleQueue(it.ssrc, it.codec, next.adaptiveTransport) }
                audioTrack = soundTrack(next); audioTimestamp = next.audio?.rtpTimestampBase ?: 0
                // The previous lease sees its retired queue and may close after the new one opens.
                audioOpened = false
            }
            config = next
            descriptions.value = listOfNotNull(track, audioTrack)
            lock.notifyAll()
        }
        fun diagnostic() = synchronized(lock) { "${queue.diagnostic} audioAu=${audio?.received ?: 0} audioDrops=${audio?.dropped ?: 0} audioQueued=${audio?.size ?: 0}" }
        fun offerAudio(packet: AudioRtp, nowUs: Long) = synchronized(lock) {
            if (!closed) { audio?.offer(packet, nowUs); lock.notifyAll() }
        }
        private fun consumerReady() { if (opened && (config.realtimeV2 || audio == null || audioOpened)) readable.complete(Unit) }
        private fun consumerClosed() { leases--; if (closed && leases == 0) retired.complete(Unit) }
        fun offer(unit: VideoAccessUnit, nowUs: Long) = synchronized(lock) {
            if (!closed) { drainFeedback(nowUs); queue.offer(unit, nowUs); lock.notifyAll() }
        }
        fun loss(nowUs: Long) = synchronized(lock) { if (!closed) { queue.discontinuity(nowUs, preservePrefix = config.adaptiveTransport); lock.notifyAll() } }
        fun tick(nowUs: Long) = synchronized(lock) { if (!closed) { drainFeedback(nowUs); queue.tick(nowUs) } }
        private fun drainFeedback(nowUs: Long) {
            feedback.getAndSet(null)?.takeIf { it.formatGeneration == track.formatGeneration && it.streamEpoch == queue.currentEpoch }
                ?.let {
                    // A cumulative snapshot may replace the first-frame notification in the
                    // atomic mailbox before IO drains it. It carries the same decoded evidence.
                    if (it.firstFrameDecoded || (it.statistics?.decodedFrames ?: 0) > 0)
                        queue.reportDecoded(it.streamEpoch, nowUs)
                    if (it.statistics != null) playback = it
                }
        }
        fun open(trackId: Long): SampleStreamLease = synchronized(lock) {
            if (trackId == audioTrack?.id) return@synchronized openAudio()
            check(!closed && !opened && trackId == track.id)
            opened = true; leases++
            object : SampleStreamLease {
                private var generation = 0L
                private var formatEpoch = 1L
                private var leaseClosed = false
                init { consumerReady() }
                override fun reportPlayback(feedback: SamplePlaybackFeedback) { this@Producer.feedback.set(feedback) }
                override fun setOutputDelayBudgetUs(additionalUs: Long) = synchronized(lock) {
                    if (!closed && !leaseClosed) queue.setOutputDelayBudgetUs(additionalUs, System.nanoTime() / 1000)
                }
                override fun read(buffer: ByteBuffer, timeoutMs: Int): SampleReadResult = synchronized(lock) {
                    if (closed || leaseClosed) return@synchronized SampleReadResult.Closed
                    val deadline = System.nanoTime() + timeoutMs.coerceIn(0, 1000) * 1_000_000L
                    while (!closed && !leaseClosed) {
                        if (generation != track.formatGeneration) {
                            generation = track.formatGeneration; formatEpoch = 1
                            return@synchronized SampleReadResult.FormatChanged(track, formatEpoch)
                        }
                        val nowUs = System.nanoTime() / 1000
                        drainFeedback(nowUs)
                        val next = queue.peek(nowUs)
                        if (next != null) {
                            if (next.epoch != formatEpoch) {
                                formatEpoch = next.epoch
                                return@synchronized SampleReadResult.FormatChanged(track, formatEpoch)
                            }
                            if (buffer.capacity() < next.unit.bytes.size)
                                return@synchronized SampleReadResult.BufferTooSmall(next.unit.bytes.size)
                            queue.remove()
                            buffer.clear(); buffer.put(next.unit.bytes); buffer.flip()
                            timestamp = unwrapRtp(next.unit.timestamp, timestamp, 32)
                            return@synchronized SampleReadResult.Sample(SampleInfo(track.id, next.epoch,
                                track.formatGeneration, next.sequence, (timestamp - config.video.rtpTimestampBase) * 100 / 9,
                                null, next.unit.keyFrame, next.discontinuity, next.unit.bytes.size, next.unit.receivedUs))
                        }
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) return@synchronized SampleReadResult.Timeout
                        lock.wait((remaining / 1_000_000).coerceAtLeast(1))
                    }
                    SampleReadResult.Closed
                }
                override fun close() = synchronized(lock) {
                    if (!leaseClosed) { leaseClosed = true; this@Producer.close(); consumerClosed(); lock.notifyAll() }
                }
            }
        }
        private fun openAudio(): SampleStreamLease {
            check(!closed && !audioOpened)
            audioOpened = true; leases++; consumerReady()
            val description = requireNotNull(audioTrack)
            val samples = requireNotNull(audio)
            val audioConfig = requireNotNull(config.audio)
            return object : SampleStreamLease {
                private var format = true
                private var leaseClosed = false
                override fun setOutputDelayBudgetUs(additionalUs: Long) = synchronized(lock) {
                    if (!closed && !leaseClosed && samples === audio)
                        samples.setOutputDelayBudgetUs(additionalUs, System.nanoTime() / 1000)
                }
                override fun read(buffer: ByteBuffer, timeoutMs: Int): SampleReadResult = synchronized(lock) {
                    if (closed || leaseClosed || samples !== audio) return@synchronized SampleReadResult.Closed
                    if (format) { format = false; return@synchronized SampleReadResult.FormatChanged(description, 1) }
                    val deadline = System.nanoTime() + timeoutMs.coerceIn(0, 1000) * 1_000_000L
                    while (!closed && !leaseClosed && samples === audio) {
                        val next = samples.peek(System.nanoTime() / 1000)
                        if (next != null) {
                            val bytes = next.packet.payload
                            if (buffer.capacity() < bytes.size) return@synchronized SampleReadResult.BufferTooSmall(bytes.size)
                            samples.remove(next)
                            buffer.clear(); buffer.put(bytes); buffer.flip()
                            audioTimestamp = unwrapRtp(next.packet.timestamp, audioTimestamp, 32)
                            return@synchronized SampleReadResult.Sample(SampleInfo(description.id, 1,
                                description.formatGeneration, next.sequence,
                                (audioTimestamp - audioConfig.rtpTimestampBase) * 1_000_000 / 48_000,
                                audioConfig.frameUs.toLong(), true, next.discontinuity, bytes.size, next.receivedUs))
                        }
                        val remaining = deadline - System.nanoTime()
                        if (remaining <= 0) return@synchronized SampleReadResult.Timeout
                        lock.wait((remaining / 1_000_000).coerceIn(1, 10))
                    }
                    SampleReadResult.Closed
                }
                override fun close() = synchronized(lock) {
                    // Optional audio failure must not revoke the video producer.
                    if (!leaseClosed) {
                        leaseClosed = true; samples.clear()
                        if (samples === audio) audioOpened = false
                        consumerClosed(); lock.notifyAll()
                    }
                }
            }
        }
        override fun close() = synchronized(lock) {
            if (!closed) {
                closed = true; streams.remove(resource, this); queue.clear(); audio?.clear(); lock.notifyAll()
                if (leases == 0) retired.complete(Unit)
            }
        }
    }
}
