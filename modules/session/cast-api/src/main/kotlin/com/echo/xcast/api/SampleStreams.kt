package com.echo.xcast.api

import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/** Immutable codec configuration; callers never share writable configuration arrays. */
class CodecConfig(bytes: ByteArray) {
    private val data = bytes.copyOf()
    fun copyBytes(): ByteArray = data.copyOf()
    override fun equals(other: Any?) = other is CodecConfig && data.contentEquals(other.data)
    override fun hashCode() = data.contentHashCode()
}

fun interface SampleStreamResolver {
    /** One consumer per track. The resource owner rejects expired identities and duplicate opens. */
    fun open(resource: MediaResourceId, trackId: Long): SampleStreamLease
    /** Low-rate descriptions for tracks joining the same resource; never a sample/event queue. */
    fun tracks(resource: MediaResourceId): Flow<List<MediaTrack>> = emptyFlow()
    /** Optional video payload counter before local admission; never consumes the stream. */
    fun receivedVideoBytes(resource: MediaResourceId): Long? = null
    companion object {
        val NONE = SampleStreamResolver { _, _ -> error("Sample stream unavailable") }
    }
}

interface SampleStreamLease : AutoCloseable {
    /** Decoder-worker notification of intentional local output waiting (0..200ms).
     * Adapters may extend bounded local retention, never source timestamps or network retries.
     * Zero resumes normal admission after a bounded drain grace; this does not request buffering.
     * Default is suitable for sources whose existing retention already covers this allowance. */
    fun setOutputDelayBudgetUs(additionalUs: Long) = Unit
    /** Nonblocking feedback from the decoder worker. Decoded is not a presentation observation. */
    fun reportPlayback(feedback: SamplePlaybackFeedback) = Unit
    /** Worker thread only. Writable direct buffer, cleared by read; SAMPLE flips it for consumption.
     * A concurrent read is rejected. close may run concurrently and wakes a blocked read.
     * No native address survives the call. Format/epoch changes are read before new samples.
     */
    fun read(buffer: ByteBuffer, timeoutMs: Int = 20): SampleReadResult
    override fun close()
}

data class SamplePlaybackFeedback(val streamEpoch: Long, val formatGeneration: Long,
    val firstFrameDecoded: Boolean, val statistics: SamplePlaybackStatistics? = null)

/** Local monotonic snapshot; counts are cumulative within the stream epoch, safe to conflate. */
data class SamplePlaybackStatistics(val sampledAtUs: Long, val decodedFrames: Long,
    val presentedFrames: Long, val decodeQueueAgeUs: Long)

data class SampleInfo(
    val trackId: Long,
    val streamEpoch: Long,
    val formatGeneration: Long,
    val sequence: Long,
    val presentationTimeUs: Long,
    val durationUs: Long?,
    val keyFrame: Boolean,
    val discontinuity: Boolean,
    val size: Int,
    val receivedTimeUs: Long = 0,
    val presentationTimeValid: Boolean = true,
)

sealed interface SampleReadResult {
    data class Sample(val info: SampleInfo) : SampleReadResult
    data class FormatChanged(val track: MediaTrack, val streamEpoch: Long) : SampleReadResult
    data class BufferTooSmall(val requiredSize: Int) : SampleReadResult
    data object Timeout : SampleReadResult
    data object EndOfStream : SampleReadResult
    data object Closed : SampleReadResult
    data class Error(val code: Int) : SampleReadResult
}

/** Fixed-size, bounded pool. No waiting, implicit growth or reuse while a borrower holds a buffer. */
class SampleBufferPool(private val capacity: Int, private val maxBuffers: Int = 2) : AutoCloseable {
    init { require(capacity > 0 && maxBuffers > 0) }
    private val available = ArrayDeque<ByteBuffer>()
    private var allocated = 0
    private var closed = false

    @Synchronized fun acquire(): BorrowedSampleBuffer? {
        if (closed) return null
        val buffer = if (available.isNotEmpty()) available.removeFirst() else {
            if (allocated == maxBuffers) return null
            ByteBuffer.allocateDirect(capacity).also { allocated++ }
        }
        buffer.clear()
        return BorrowedSampleBuffer(buffer, ::recycle)
    }

    @Synchronized private fun recycle(buffer: ByteBuffer) {
        if (closed) allocated-- else available.addLast(buffer)
    }

    @Synchronized override fun close() {
        if (closed) return
        closed = true
        allocated -= available.size
        available.clear()
    }
}

class BorrowedSampleBuffer internal constructor(
    private val value: ByteBuffer,
    private val recycle: (ByteBuffer) -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean()
    val buffer: ByteBuffer get() { check(!closed.get()) { "Buffer lease is closed" }; return value }
    override fun close() { if (closed.compareAndSet(false, true)) recycle(value) }
}
