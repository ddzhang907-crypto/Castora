package com.echo.xcast.realtime.sync

/** Estimate only: shared source PTS plus live PCM/device queue depth, not a speaker timestamp.
 * Audio never waits. Video may request a release deadline up to 40ms ahead; stale/missing audio
 * immediately restores independent presentation. No remote wall clock enters this calculation. */
internal class BoundedAvClock {
    private data class Anchor(val mediaUs: Long, val sampledUs: Long)
    @Volatile private var anchor: Anchor? = null
    fun clear() { anchor = null }

    fun audioWritten(endPtsUs: Long, queuedUs: Long, nowUs: Long) {
        if (queuedUs !in 0..150_000 || endPtsUs < 0 || nowUs <= 0) { clear(); return }
        anchor = Anchor(endPtsUs - queuedUs, nowUs)
    }

    fun skewUs(videoPtsUs: Long, nowUs: Long): Long? {
        val audio = anchor ?: return null
        val age = nowUs - audio.sampledUs
        if (age !in 0..150_000) return null
        return videoPtsUs - (audio.mediaUs + age)
    }

    fun videoDelayUs(videoPtsUs: Long, nowUs: Long): Long {
        val skew = skewUs(videoPtsUs, nowUs) ?: return 0
        // Large jumps indicate recovery, a clock discontinuity, or an unreliable estimate.
        return if (skew in 15_001..150_000) (skew - 15_000).coerceAtMost(40_000) else 0
    }
}
