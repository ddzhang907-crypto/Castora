package com.echo.xcast.api

/** Times are relative to the current media window, including live DVR windows. */
data class MediaTimeRange(val startMs: Long, val endMs: Long) {
    init { require(startMs >= 0 && endMs >= startMs) }
}

/** Conservative player observations; missing ranges never imply a fully loaded file. */
data class TimelineObservation(
    val buffered: List<MediaTimeRange> = emptyList(),
    val seekable: List<MediaTimeRange> = emptyList(),
    val live: Boolean = false,
    val observedAtMs: Long = 0,
)
