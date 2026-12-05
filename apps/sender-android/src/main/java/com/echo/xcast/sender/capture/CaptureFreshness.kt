package com.echo.xcast.sender.capture

/** A drained AudioRecord is the live capture edge, even on devices with a slow playback mixer.
 * Keep raw hardware age for diagnostics; discard local backlog beyond that live edge.
 */
internal class CaptureFreshness {
    var upstreamUs = 0L
        private set
    fun drained(lastFrameEndUs: Long, nowUs: Long) {
        val age = nowUs - lastFrameEndUs
        if (age in 0..200_000) upstreamUs = age
    }
    fun stale(firstFrameUs: Long, nowUs: Long, frameUs: Int): Boolean =
        nowUs - firstFrameUs > maxOf(60_000, upstreamUs + frameUs + 30_000)
}
