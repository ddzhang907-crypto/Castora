package com.echo.xcast.api

/** Session-local intent. Network recovery and decoder safety are independent of this mode. */
enum class MirrorPlaybackMode { FAST, SYNCHRONIZED }
enum class MirrorSyncStatus { FAST, APPLYING, WAITING_FOR_CLOCK, SYNCHRONIZED, LIMITED, UNAVAILABLE }

data class MirrorPlaybackState(
    val requested: MirrorPlaybackMode = MirrorPlaybackMode.FAST,
    val effective: MirrorPlaybackMode = MirrorPlaybackMode.FAST,
    val status: MirrorSyncStatus = MirrorSyncStatus.FAST,
    val revision: Long = 0,
)

/** Nonblocking request. Actual application is reported through PlaybackEvent, with its revision. */
fun interface MirrorPlaybackControl {
    fun setMode(mode: MirrorPlaybackMode, revision: Long)
}

/** Describes timestamps, not scheduling policy. Arrival timestamps are never COMMON_SOURCE. */
enum class SampleTimebase { INDEPENDENT, COMMON_SOURCE }
