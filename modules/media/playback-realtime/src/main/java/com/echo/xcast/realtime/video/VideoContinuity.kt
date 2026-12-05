package com.echo.xcast.realtime.video

import com.echo.xcast.api.MediaTrack
import com.echo.xcast.api.SampleInfo

/** Decoder dependency boundary. Never feed a P frame into a fresh or discontinuous decoder. */
internal class VideoContinuity {
    private var track: MediaTrack? = null
    private var epoch = 0L
    private var waitingForKey = true
    fun format(track: MediaTrack, epoch: Long) {
        require(isSupported(track)) { "Unsupported ${track.mimeType} format: ${track.width}x${track.height}" }
        require(epoch > 0)
        this.track = track; this.epoch = epoch; reset()
    }
    fun reset() { waitingForKey = true }
    fun accept(info: SampleInfo): Boolean {
        val format = track ?: return false
        if (info.trackId != format.id || info.streamEpoch != epoch || info.formatGeneration != format.formatGeneration) return false
        if (info.discontinuity) reset()
        if (waitingForKey && !info.keyFrame) return false
        waitingForKey = false
        return true
    }
    companion object {
        const val MAX_SAMPLE_BYTES = 4 * 1024 * 1024
        fun isSupported(track: MediaTrack) = track.mimeType in listOf("video/avc", "video/hevc") &&
            track.width in 1..3840 && track.height in 1..3840 && minOf(track.width, track.height) <= 2160 &&
            track.frameRate in 0..60 &&
            track.codecSpecificData.size == (if (track.mimeType == "video/hevc") 1 else 2) &&
            track.codecSpecificData.all { it.copyBytes().isNotEmpty() }
    }
}

/** Native supplies CLOCK_MONOTONIC microseconds, matching System.nanoTime, not elapsedRealtime. */
internal object VideoSchedule {
    const val MAX_AHEAD_US = 2_000_000L
    const val MAX_LATE_US = 250_000L
    enum class Decision { WAIT, RENDER, DROP }
    fun decide(ptsUs: Long, nowUs: Long): Decision {
        require(ptsUs > 0 && ptsUs <= Long.MAX_VALUE - MAX_AHEAD_US)
        val ahead = ptsUs - nowUs
        require(ahead <= MAX_AHEAD_US) { "Video clock outside scheduling window" }
        return when {
            ahead > 0 -> Decision.WAIT
            ahead < -MAX_LATE_US -> Decision.DROP
            else -> Decision.RENDER
        }
    }
}
