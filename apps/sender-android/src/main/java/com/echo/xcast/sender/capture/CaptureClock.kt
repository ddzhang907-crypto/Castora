package com.echo.xcast.sender.capture

/** AudioRecord frame positions are relative to startRecording; timestamps use CLOCK_MONOTONIC. */
internal class CaptureClock(private val rate: Int) {
    private var anchor: Long? = null
    private var last = Long.MIN_VALUE
    var precise = false; private set
    fun update(frame: Long, timestampUs: Long, nowUs: Long) {
        if (frame < 0 || timestampUs <= 0 || timestampUs > nowUs + 20_000 || nowUs - timestampUs > 1_000_000) return
        anchor = timestampUs - frame * 1_000_000 / rate; precise = true
    }
    fun fallback(framesRead: Long, readCompletedUs: Long) {
        if (anchor == null) anchor = readCompletedUs - framesRead * 1_000_000 / rate
    }
    fun timeUs(firstFrame: Long): Long {
        val value = estimateUs(firstFrame)
        return maxOf(value, if (last == Long.MIN_VALUE) value else last + 1).also { last = it }
    }
    /** Re-anchor an already encoded AU to the latest hardware timestamp without changing input order. */
    fun estimateUs(firstFrame: Long): Long = requireNotNull(anchor) + firstFrame * 1_000_000 / rate
}
