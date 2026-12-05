package com.echo.xcast.realtime.container

import com.echo.xcast.realtime.audio.RealtimeAudioPolicy
import com.echo.xcast.realtime.diagnostics.VideoDiagnosticLease
import com.echo.xcast.realtime.diagnostics.VideoStartupDiagnostics
import com.echo.xcast.realtime.sync.MirrorAvSync
import com.echo.xcast.realtime.video.VideoContinuity
import com.echo.xcast.realtime.video.VideoStartupLease

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow

/** Playback-owned, bounded elementary samples. Container and sample leases have separate owners. */
internal class ExtractedSamples(private val requestKeyFrame: () -> Unit, private val nowUs: () -> Long = { System.nanoTime() / 1000 },
    private val recovery: (Boolean) -> Unit = { if (it) requestKeyFrame() },
    private val diagnostic: (String) -> Unit = {}, awaitInitialVideo: Boolean = false) : AutoCloseable {
    val tracks = MutableStateFlow<List<MediaTrack>>(emptyList())
    @Volatile var receivedVideoBytes = 0L
        private set
    // Wired by the demux owner before publishing samples; native AirPlay never uses it.
    var onVideoFrameDecoded: () -> Unit = {}
    private val queues = ConcurrentHashMap<Long, TrackQueue>()
    @Volatile private var closed = false
    @Volatile private var videoDamageBeforeFormat = false
    private var initialVideoPending = awaitInitialVideo // demux producer only
    init { if (awaitInitialVideo) recovery(true) }
    fun track(id: Long) = queues.getOrPut(id) { check(!closed); TrackQueue(id) }
    fun open(id: Long) = (queues[id] ?: error("Unknown extracted track")).open()
    fun discontinuity(reason: ContainerDiscontinuity?) {
        // Transport gaps discard parser fragments, not already complete audio AUs or PCM.
        // Keep source changes and unclassified legacy boundaries as decoder resets.
        val soft = when (reason) {
            ContainerDiscontinuity.PACKET_LOSS, ContainerDiscontinuity.BUFFER_DISCARD -> true
            ContainerDiscontinuity.SOURCE_RESET, null -> false
        }
        queues.values.forEach { it.discontinuity(soft, reason?.name ?: "CONTAINER_BOUNDARY") }
        if (tracks.value.none { it.mimeType.startsWith("video/") } && !videoDamageBeforeFormat) {
            videoDamageBeforeFormat = true; recovery(true)
        }
    }
    override fun close() { closed = true; queues.values.forEach { it.close() } }
    private data class Sample(val bytes: ByteArray, val info: SampleInfo)

    inner class TrackQueue(private val id: Long) {
        private val lock = java.lang.Object()
        private val samples = ArrayDeque<Sample>()
        private var format: MediaTrack? = null
        private var epoch = 1L
        private var sequence = 0L
        private var bytes = 0
        private var audioGap = false
        private var audioReadGap = false
        private var opened = false
        private var readerClosed = false
        private var stopped = false
        private val audioEvents = linkedMapOf<String, Long>()
        private var audioReportAt = 0L
        private var audioDiscarded = 0L
        private var videoDiagnostics: VideoStartupDiagnostics? = null
        private var videoQueue: ContainerVideoQueue? = null
        private val video get() = format?.mimeType?.startsWith("video/") == true
        // Only local decoder waiting gets this allowance; packet timestamps and byte caps stay fixed.
        private var outputDelayUs = 0L
        private var drainingDelayUs = 0L
        private var drainUntilUs = 0L
        private fun delayAllowanceUs() = maxOf(outputDelayUs, if (nowUs() < drainUntilUs) drainingDelayUs else 0L)
        private fun sampleLimit() = ContainerReceivePolicy.AUDIO_SAMPLES + ((delayAllowanceUs() + 7_999) / 8_000).toInt()
        private fun audioAgeLimit() = MAX_AUDIO_AGE_US + delayAllowanceUs()
        fun format(value: MediaTrack) = synchronized(lock) {
            val previous = format
            val next = value.copy(id = id, formatGeneration = previous?.formatGeneration ?: 1)
            if (previous == next) return@synchronized
            format = next.copy(formatGeneration = (previous?.formatGeneration ?: 0) + 1)
            if (video && videoQueue == null) {
                val trace = VideoStartupDiagnostics(id, nowUs, diagnostic).also { videoDiagnostics = it }
                videoQueue = ContainerVideoQueue(nowUs, recovery, trace, { diagnostic("track=$id $it") },
                    ::delayAllowanceUs, initialVideoPending || videoDamageBeforeFormat)
                initialVideoPending = false; videoDamageBeforeFormat = false
            }
            reset("FORMAT_CHANGE")
            tracks.value = queues.values.mapNotNull { it.format }.sortedBy { it.id }
            lock.notifyAll()
        }
        private fun audioDiagnostic(action: String, reason: String, incomingAgeUs: Long = -1, discarded: Int = 0,
            discardedOldestAgeUs: Long = -1) {
            if (video) return
            audioDiscarded += discarded
            val count = (audioEvents[reason] ?: 0) + 1
            audioEvents[reason] = count
            val now = nowUs()
            // Keep new causes and hard boundaries; repeated local loss is a cumulative report.
            if (count > 1 && action != "reset" && now < audioReportAt) return
            audioReportAt = now + 30_000_000
            val oldestAge = samples.peekFirst()?.let { now - it.info.receivedTimeUs } ?: -1
            diagnostic("TS audio queue action=$action reason=$reason track=$id epoch=$epoch " +
                "queued=${samples.size} bytes=$bytes oldestAgeUs=$oldestAge incomingAgeUs=$incomingAgeUs " +
                "discarded=$discarded discardedTotal=$audioDiscarded discardedOldestAgeUs=$discardedOldestAgeUs " +
                "nextEpoch=${if (action == "reset") epoch + 1 else epoch} " +
                "counts=$audioEvents")
        }
        private fun reset(reason: String = "VIDEO_RECOVERY", incomingAgeUs: Long = -1) {
            videoQueue?.reset(reason)
            audioDiagnostic("reset", reason, incomingAgeUs, samples.size)
            samples.clear(); bytes = 0; epoch++; audioGap = false; audioReadGap = false
        }
        private fun discardAudioPrefix(reason: String, incomingBytes: Int = 0) {
            val now = nowUs()
            var removed = 0
            var oldestDiscarded = -1L
            // Age is checked again on delivery: RTP reordering can put an older arrival
            // behind a fresh one. Never refresh timestamps or erase the whole queue.
            while (samples.isNotEmpty() && when (reason) {
                "CAPACITY" -> samples.size >= sampleLimit() || bytes + incomingBytes > MAX_AUDIO_BYTES
                else -> now - samples.first.info.receivedTimeUs > audioAgeLimit()
            }) {
                val sample = samples.removeFirst()
                oldestDiscarded = maxOf(oldestDiscarded, now - sample.info.receivedTimeUs)
                bytes -= sample.bytes.size; removed++
            }
            if (removed > 0) {
                // Apply to the first retained delivery, not just the next producer offer.
                audioReadGap = true
                audioDiagnostic("drop_prefix", reason, discarded = removed, discardedOldestAgeUs = oldestDiscarded)
            }
        }
        fun discontinuity(soft: Boolean = false, reason: String = "CONTAINER_BOUNDARY") = synchronized(lock) {
            when {
                video -> {
                    val preserve = soft || reason == "PID_CONTINUITY"
                    if (!preserve) videoQueue?.reset(reason)
                    videoQueue?.discontinuity(reason, preserve)
                }
                soft -> { audioDiagnostic("soft_gap", reason); audioGap = true }
                else -> reset(reason)
            }
            lock.notifyAll()
        }
        fun offer(data: ByteArray, pts: Long, keyFrame: Boolean, receivedUs: Long) = synchronized(lock) {
            if (closed || stopped || readerClosed) return@synchronized
            val track = format ?: return@synchronized
            require(data.size in 1..if (video) VideoContinuity.MAX_SAMPLE_BYTES else RealtimeAudioPolicy.MAX_AU_BYTES)
            if (video) receivedVideoBytes += data.size
            if (video) {
                videoQueue!!.offer(data, SampleInfo(id, 0, track.formatGeneration, 0, pts, null, keyFrame,
                    false, data.size, receivedUs, presentationTimeValid = pts >= 0))
                lock.notifyAll()
                return@synchronized
            } else {
                discardAudioPrefix("QUEUED_AGE")
                val age = nowUs() - receivedUs
                if (age > audioAgeLimit()) {
                    audioDiagnostic("drop_incoming", "INCOMING_AGE", age, 1)
                    // Existing complete AUs precede this gap; mark only subsequent input.
                    audioGap = true
                    return@synchronized
                }
                discardAudioPrefix("CAPACITY", data.size)
            }
            val info = SampleInfo(id, epoch, track.formatGeneration, ++sequence, pts, null, keyFrame,
                !video && audioGap, data.size, receivedUs, presentationTimeValid = pts >= 0)
            audioGap = false
            samples.addLast(Sample(data, info)); bytes += data.size; lock.notifyAll()
        }
        fun open(): SampleStreamLease = synchronized(lock) {
            check(!closed && !stopped && !opened)
            opened = true
            object : VideoDiagnosticLease, VideoStartupLease {
                override fun setOutputDelayBudgetUs(additionalUs: Long) = synchronized(lock) {
                    require(additionalUs in 0..MirrorAvSync.MAX_WAIT_US)
                    if (additionalUs == outputDelayUs) return@synchronized
                    if (additionalUs < outputDelayUs) {
                        drainingDelayUs = outputDelayUs; drainUntilUs = nowUs() + outputDelayUs
                    }
                    outputDelayUs = additionalUs
                }
                override fun requestVideoKeyFrame() = requestKeyFrame()
                override val videoDiagnostics get() = this@TrackQueue.videoDiagnostics
                override fun videoSampleSubmitted(info: SampleInfo) = synchronized(lock) {
                    videoQueue?.reportSubmitted(info.streamEpoch)
                    Unit
                }
                override fun videoFrameDecoded(streamEpoch: Long) = synchronized(lock) {
                    if (video && !closed && !stopped && !readerClosed && videoQueue?.reportDecoded(streamEpoch) == true) {
                        onVideoFrameDecoded()
                    }
                }
                private val reading = AtomicBoolean()
                private var readEpoch = 0L
                override fun read(buffer: ByteBuffer, timeoutMs: Int): SampleReadResult {
                    require(timeoutMs in 0..1000 && !buffer.isReadOnly)
                    check(reading.compareAndSet(false, true))
                    try { return synchronized(lock) {
                        buffer.clear()
                        if ((if (video) videoQueue?.peek() == null else samples.isEmpty()) &&
                            !closed && !stopped && !readerClosed && readEpoch == (videoQueue?.epoch ?: epoch) && timeoutMs > 0) lock.wait(timeoutMs.toLong())
                        if (closed || stopped || readerClosed) return@synchronized SampleReadResult.Closed
                        val config = format ?: return@synchronized SampleReadResult.Timeout
                        if (video) {
                            val queue = videoQueue!!
                            val sample = queue.peek()
                            // Finish a complete pre-gap prefix before flushing for the new IDR.
                            val nextEpoch = sample?.info?.streamEpoch ?: queue.epoch
                            if (readEpoch != nextEpoch) { readEpoch = nextEpoch; return@synchronized SampleReadResult.FormatChanged(config, nextEpoch) }
                            if (sample == null) return@synchronized SampleReadResult.Timeout
                            if (buffer.remaining() < sample.bytes.size) return@synchronized SampleReadResult.BufferTooSmall(sample.bytes.size)
                            queue.remove()
                            buffer.put(sample.bytes); buffer.flip()
                            if (sample.info.keyFrame) videoDiagnostics?.idr("dequeued", sample.info)
                            return@synchronized SampleReadResult.Sample(sample.info)
                        }
                        if (readEpoch != epoch) { readEpoch = epoch; return@synchronized SampleReadResult.FormatChanged(config, epoch) }
                        if (!video) discardAudioPrefix("READ_AGE")
                        val sample = samples.peekFirst() ?: return@synchronized SampleReadResult.Timeout
                        if (buffer.remaining() < sample.bytes.size) return@synchronized SampleReadResult.BufferTooSmall(sample.bytes.size)
                        samples.removeFirst(); bytes -= sample.bytes.size
                        buffer.put(sample.bytes); buffer.flip()
                        val info = if (!video && audioReadGap) sample.info.copy(discontinuity = true) else sample.info
                        audioReadGap = false
                        if (video && info.keyFrame) videoDiagnostics?.idr("dequeued", info)
                        SampleReadResult.Sample(info)
                    } } finally { reading.set(false) }
                }
                override fun close() = synchronized(lock) { readerClosed = true; reset("READER_CLOSE"); lock.notifyAll() }
            }
        }
        fun close() = synchronized(lock) { stopped = true; reset("CLOSE"); lock.notifyAll() }
    }
    private companion object {
        const val MAX_AUDIO_BYTES = ContainerReceivePolicy.AUDIO_SAMPLES * RealtimeAudioPolicy.MAX_AU_BYTES
        // Expiry tolerance only, never a startup wait; the PCM sink still enforces
        // the original 500 ms receiver-to-output bound across all layers.
        const val MAX_AUDIO_AGE_US = ContainerReceivePolicy.AUDIO_AGE_US
    }
}
