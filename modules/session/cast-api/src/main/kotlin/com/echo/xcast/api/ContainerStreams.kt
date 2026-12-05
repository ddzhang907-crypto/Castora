package com.echo.xcast.api

import java.nio.ByteBuffer

/** Transport supplies container bytes. Demuxing and all codec work belong to the playback side. */
fun interface ContainerStreamResolver {
    fun open(resource: MediaResourceId): ContainerStreamLease
    companion object {
        val NONE = ContainerStreamResolver { error("Container stream unavailable") }
    }
}

interface ContainerStreamLease : AutoCloseable {
    /** Worker only; bounded wait. close() is concurrent-safe and wakes a blocked reader. */
    fun read(buffer: ByteBuffer, timeoutMs: Int = 20): ContainerReadResult
    /** Optional, rate-limited protocol feedback. Never blocks the decoder thread. */
    fun requestKeyFrame() = Unit
    /** Persistent video recovery feedback; false means a valid random access frame arrived. */
    fun setVideoRecoveryNeeded(needed: Boolean) { if (needed) requestKeyFrame() }
    /** Optional startup feedback after a current video epoch produces a decoded frame.
     * Transport may end temporary retention once caught up. Never waits for UI/rendering. */
    fun onVideoFrameDecoded() = Unit
    override fun close()
}

enum class ContainerDiscontinuity { PACKET_LOSS, BUFFER_DISCARD, SOURCE_RESET }

sealed interface ContainerReadResult {
    /** Buffer is flipped; bytes are complete transport payload, with RTP headers removed. */
    data class Data(val size: Int, val epoch: Long, val receivedTimeUs: Long,
        val discontinuity: Boolean, val reason: ContainerDiscontinuity? = null) : ContainerReadResult
    data class BufferTooSmall(val requiredSize: Int) : ContainerReadResult
    data object Timeout : ContainerReadResult
    data object Closed : ContainerReadResult
    data class Error(val detail: String) : ContainerReadResult
}
