package com.echo.xcast.realtime.video

/** Owns at most four decoded buffer indices, never pixel copies or compressed reference frames.
 * The codec worker keeps pumping input/output while these short deadlines elapse. */
internal class BoundedVideoOutput {
    data class Frame(val index: Int, val ptsUs: Long, val dueUs: Long)
    private val frames = ArrayDeque<Frame>(4)
    val size: Int get() = frames.size

    fun offer(index: Int, ptsUs: Long, nowUs: Long, delayUs: Long, release: (Frame, Boolean) -> Unit) {
        require(index >= 0 && delayUs in 0..40_000)
        if (frames.size == 4) release(frames.removeFirst(), false)
        // A changing estimate must not reverse presentation order or extend an older deadline.
        val due = maxOf(nowUs + delayUs, frames.lastOrNull()?.dueUs ?: nowUs)
        frames.addLast(Frame(index, ptsUs, due))
    }

    fun drain(nowUs: Long, force: Boolean = false, release: (Frame, Boolean) -> Unit) {
        while (frames.firstOrNull()?.let { force || it.dueUs <= nowUs } == true) {
            val frame = frames.removeFirst()
            val newerReady = frames.firstOrNull()?.let { force || it.dueUs <= nowUs } == true
            release(frame, !newerReady)
        }
    }

    fun discard(release: (Frame, Boolean) -> Unit) {
        while (frames.isNotEmpty()) release(frames.removeFirst(), false)
    }

    /** MediaCodec.flush/release invalidates the indices; do not release them a second time. */
    fun clear() = frames.clear()
}
