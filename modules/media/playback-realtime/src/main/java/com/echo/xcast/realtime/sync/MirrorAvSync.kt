package com.echo.xcast.realtime.sync

import com.echo.xcast.api.*

/** Session-owned source-clock mapping. Source PTS and output timestamps are mandatory.
 * Delays are per-sample bounded deadlines; callers continue servicing close and mode changes.
 * Arrival time alone is never accepted as a source timestamp. */
internal class MirrorAvSync : MirrorPlaybackControl {
    private data class Anchor(val offsetUs: Long, val sampledUs: Long)
    private var audio: Anchor? = null
    private var video: Anchor? = null
    private var audioOutput: Anchor? = null
    private var videoOutput: Anchor? = null
    private var supported = false
    private var state = MirrorPlaybackState()
    @Synchronized fun configure(commonSource: Boolean) { supported = commonSource; clear() }
    @Synchronized override fun setMode(mode: MirrorPlaybackMode, revision: Long) {
        if (revision < state.revision) return
        state = MirrorPlaybackState(mode, MirrorPlaybackMode.FAST,
            if (mode == MirrorPlaybackMode.FAST) MirrorSyncStatus.FAST else MirrorSyncStatus.WAITING_FOR_CLOCK, revision)
        clear()
    }
    @Synchronized fun clear() { audio = null; video = null; audioOutput = null; videoOutput = null }
    @Synchronized fun outputDelayBudgetUs() =
        if (supported && state.requested == MirrorPlaybackMode.SYNCHRONIZED) MAX_WAIT_US else 0L
    @Synchronized fun audio(endPtsUs: Long?, queuedUs: Long, nowUs: Long, timestampValid: Boolean, imposedUs: Long) {
        val next = if (endPtsUs != null && timestampValid && queuedUs in 0..500_000)
            Anchor(endPtsUs - queuedUs - nowUs + imposedUs, nowUs) else null
        if (next != null && audio?.let { kotlin.math.abs(it.offsetUs - next.offsetUs) > 1_000_000 } == true) clear()
        audio = next
        audioOutput = next?.copy(offsetUs = next.offsetUs - imposedUs)
    }
    @Synchronized fun video(ptsUs: Long?, nowUs: Long, imposedUs: Long) {
        val next = ptsUs?.let { Anchor(it - nowUs + imposedUs, nowUs) }
        if (next != null && video?.let { kotlin.math.abs(it.offsetUs - next.offsetUs) > 1_000_000 } == true) clear()
        video = next
    }
    @Synchronized fun presented(ptsUs: Long, nowUs: Long) {
        videoOutput = video?.let { Anchor(ptsUs - nowUs, nowUs) }
    }
    @Synchronized fun audioDelayUs(nowUs: Long) = delay(true, nowUs)
    @Synchronized fun videoDelayUs(nowUs: Long) = delay(false, nowUs)
    /** Absolute source-clock deadlines preserve cadence even when several samples arrived
     * while a previous one waited. Never add the full wait again to each dequeued sample. */
    @Synchronized fun videoWaitUs(ptsUs: Long, nowUs: Long): Long {
        val hold = delay(false, nowUs)
        val baseline = video ?: return 0
        return if (hold == 0L) 0 else (ptsUs - baseline.offsetUs + hold - nowUs).coerceIn(0, MAX_WAIT_US)
    }
    @Synchronized fun audioWaitUs(ptsUs: Long?, queuedUs: Long, nowUs: Long): Long {
        val hold = delay(true, nowUs)
        val baseline = audio ?: return 0
        if (ptsUs == null || hold == 0L) return 0
        return (ptsUs - baseline.offsetUs + hold - queuedUs - nowUs).coerceIn(0, MAX_WAIT_US)
    }
    @Synchronized fun videoReady(ptsUs: Long?, receivedUs: Long, decodeUs: Long, nowUs: Long) {
        // The transport receive timestamp excludes deliberate waiting in our input worker.
        val next = ptsUs?.takeIf { receivedUs > 0 && decodeUs in 0..500_000 }
            ?.let { Anchor(it - receivedUs - decodeUs, nowUs) }
        if (next != null && video?.let { kotlin.math.abs(it.offsetUs - next.offsetUs) > 1_000_000 } == true) clear()
        video = next
    }
    private fun offsets(nowUs: Long): Pair<Long, Long>? {
        val a = audio ?: return null
        val v = video ?: return null
        if (nowUs - a.sampledUs !in 0..500_000 || nowUs - v.sampledUs !in 0..500_000) return null
        return a.offsetUs to v.offsetUs
    }
    private fun delay(forAudio: Boolean, nowUs: Long): Long {
        if (!supported || state.requested == MirrorPlaybackMode.FAST) return 0
        val (a, v) = offsets(nowUs) ?: return 0
        return ((if (forAudio) a - v else v - a) - TOLERANCE_US).coerceIn(0, MAX_WAIT_US)
    }
    @Synchronized fun snapshot(nowUs: Long): MirrorPlaybackState {
        if (state.requested == MirrorPlaybackMode.FAST) return state
        val offsets = offsets(nowUs)
        val status = when {
            !supported -> MirrorSyncStatus.UNAVAILABLE
            offsets == null -> MirrorSyncStatus.WAITING_FOR_CLOCK
            kotlin.math.abs(offsets.first - offsets.second) > MAX_WAIT_US + TOLERANCE_US -> MirrorSyncStatus.LIMITED
            audioOutput == null || videoOutput == null -> MirrorSyncStatus.APPLYING
            nowUs - videoOutput!!.sampledUs !in 0..500_000 -> MirrorSyncStatus.WAITING_FOR_CLOCK
            kotlin.math.abs(audioOutput!!.offsetUs - videoOutput!!.offsetUs) > 30_000 -> MirrorSyncStatus.APPLYING
            else -> MirrorSyncStatus.SYNCHRONIZED
        }
        return state.copy(effective = if (offsets != null && supported) MirrorPlaybackMode.SYNCHRONIZED else MirrorPlaybackMode.FAST, status = status)
    }
    companion object {
        const val MAX_WAIT_US = 200_000L
        const val TOLERANCE_US = 15_000L
    }
}
