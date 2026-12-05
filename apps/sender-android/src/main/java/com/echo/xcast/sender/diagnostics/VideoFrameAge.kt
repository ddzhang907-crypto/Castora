package com.echo.xcast.sender.diagnostics

import com.echo.xcast.sender.encode.EncodedVideo

/** Surface PTS is an input timestamp, not a codec completion timestamp. Never rebase it to the first output. */
internal fun videoPtsClock(ptsUs: Long, encoderId: Long, outputUs: Long): String = when {
    ptsUs <= 0 || encoderId <= 0 -> "unknown"
    ptsUs < encoderId -> "before_encoder"
    ptsUs > outputUs -> "future"
    else -> "monotonic_candidate"
}

/** Fixed storage. Percentiles cover the latest 256 samples; count/max cover the entire report interval. */
internal class FrameAgeWindow {
    private val values = LongArray(256)
    private var size = 0
    private var cursor = 0
    private var count = 0L
    private var maximum = 0L
    fun add(value: Long) {
        if (value < 0) return
        values[cursor] = value; cursor = (cursor + 1) % values.size
        size = minOf(size + 1, values.size); count++; maximum = maxOf(maximum, value)
    }
    fun summary(): String {
        if (size == 0) return "unknown"
        val sorted = values.copyOf(size).apply { sort() }
        return "n=$count,kept=$size,p50=${sorted[(size * 50 + 99) / 100 - 1]}," +
            "p95=${sorted[(size * 95 + 99) / 100 - 1]},max=$maximum"
    }
    fun clear() { size = 0; cursor = 0; count = 0; maximum = 0 }
}

/** Called on the owning worker, including while idle. The log switch can change during a live session. */
internal class FrameAgeReportGate(private val verbose: () -> Boolean) {
    private var nextPollUs = 0L
    private var lastReportUs: Long? = null
    private var active = false
    fun enabled(nowUs: Long): Boolean {
        if (nowUs >= nextPollUs) {
            active = verbose()
            nextPollUs = nowUs + 1_000_000
            if (!active) lastReportUs = null
        }
        return active
    }
    fun due(nowUs: Long): Boolean {
        if (!enabled(nowUs)) return false
        val interval = 2_000_000
        return (lastReportUs?.let { nowUs - it >= interval } ?: true).also { if (it) lastReportUs = nowUs }
    }
    fun reset() { nextPollUs = 0; lastReportUs = null }
}

/** No codec, pacing or recovery decisions depend on these observations. Each instance has one owner. */
internal class VideoFrameAgeDiagnostics(
    private val outputStage: Boolean,
    private val context: () -> String,
    verbose: () -> Boolean,
    private val write: (String) -> Unit,
) {
    private val gate = FrameAgeReportGate(verbose)
    private val names = if (outputStage) listOf("ptsToOutputUs", "outputToReleaseUs", "dequeueCallUs", "outputGapUs")
        else listOf("ptsToSendStartUs", "outputToOfferUs", "offerToSendStartUs", "sendDurationUs", "ptsToSendEndUs")
    private val windows = names.map { FrameAgeWindow() }
    private var startedUs = 0L
    private var count = 0L
    private var invalidPts = 0L
    private var duplicatePts = 0L
    private var regressedPts = 0L
    private var sent = 0L
    private var aborted = 0L
    private var previousPts = 0L
    private var previousOutput = 0L
    private var lastAtUs = 0L
    private val last = Point()
    private val oldest = Point()
    private var oldestAge = -1L

    fun output(frame: EncodedVideo, dequeueStartedUs: Long) {
        if (!gate.enabled(frame.outputReleasedUs)) return
        val valid = observe(frame, frame.outputReleasedUs, frame.outputAvailableUs)
        if (valid) windows[0].add(frame.outputAvailableUs - frame.ptsUs)
        windows[1].add(frame.outputReleasedUs - frame.outputAvailableUs)
        windows[2].add(frame.outputAvailableUs - dequeueStartedUs)
        if (previousOutput > 0) windows[3].add(frame.outputAvailableUs - previousOutput)
        if (previousPts > 0) {
            if (frame.ptsUs == previousPts) duplicatePts++
            if (frame.ptsUs < previousPts) regressedPts++
        }
        previousPts = frame.ptsUs; previousOutput = frame.outputAvailableUs
    }

    fun send(frame: EncodedVideo, beginUs: Long, endUs: Long, completed: Boolean) {
        if (!gate.enabled(endUs)) return
        val valid = observe(frame, endUs, beginUs)
        last.beginUs = beginUs; last.endUs = endUs; last.completed = completed
        if (oldest.encoderId == frame.encoderId && oldest.frame == frame.encoderFrame) {
            oldest.beginUs = beginUs; oldest.endUs = endUs; oldest.completed = completed
        }
        if (valid) windows[0].add(beginUs - frame.ptsUs)
        if (frame.offeredUs > 0) {
            windows[1].add(frame.offeredUs - frame.outputAvailableUs)
            windows[2].add(beginUs - frame.offeredUs)
        }
        if (completed) {
            sent++; windows[3].add(endUs - beginUs)
            if (valid) windows[4].add(endUs - frame.ptsUs)
        } else aborted++
    }

    private fun observe(frame: EncodedVideo, nowUs: Long, ageAtUs: Long): Boolean {
        if (count == 0L) startedUs = nowUs
        count++; lastAtUs = nowUs; last.set(frame)
        val valid = videoPtsClock(frame.ptsUs, frame.encoderId, frame.outputAvailableUs) == "monotonic_candidate"
        if (!valid) invalidPts++
        else if (ageAtUs - frame.ptsUs > oldestAge) {
            oldestAge = ageAtUs - frame.ptsUs; oldest.set(frame)
        }
        return valid
    }

    fun report(nowUs: Long, reason: String = "periodic", force: Boolean = false) {
        if (lastAtUs == 0L || !gate.enabled(nowUs)) return
        if (!force && !gate.due(nowUs)) return
        // Idle reports expose stale output instead of claiming a fresh zero-latency sample.
        if (count == 0L && (force || lastAtUs == 0L)) return
        write("event=${if (outputStage) "encoder_age" else "sender_age"} ${context()} reason=$reason " +
            "reportUs=$nowUs windowUs=${nowUs - startedUs} frames=$count sampleAgeUs=${nowUs - lastAtUs} " +
            "ptsSource=surface_input clockCheck=encoder_lifetime invalidPts=$invalidPts " +
            "duplicatePts=$duplicatePts regressedPts=$regressedPts sent=$sent aborted=$aborted " +
            names.indices.joinToString(" ") { "${names[it]}=[${windows[it].summary()}]" } +
            " last=[${last.summary()}] oldest=[${if (oldestAge < 0) "unknown" else oldest.summary()}]")
        windows.forEach { it.clear() }
        count = 0; startedUs = nowUs
        invalidPts = 0; duplicatePts = 0; regressedPts = 0; sent = 0; aborted = 0; oldestAge = -1
    }

    fun endSegment(nowUs: Long, reason: String) {
        report(nowUs, reason, force = true)
        lastAtUs = 0; previousPts = 0; previousOutput = 0
        gate.reset()
    }

    /** Only timestamps/identifiers are retained; never hold encoded payloads for diagnostics. */
    private class Point {
        var encoderId = 0L; var frame = 0L; var pts = 0L
        var output = 0L; var released = 0L; var offered = 0L
        var beginUs = 0L; var endUs = 0L; var completed = false
        fun set(value: EncodedVideo) {
            encoderId = value.encoderId; frame = value.encoderFrame; pts = value.ptsUs
            output = value.outputAvailableUs; released = value.outputReleasedUs; offered = value.offeredUs
            beginUs = 0; endUs = 0; completed = false
        }
        fun summary() = "encoderId=$encoderId,frame=$frame,ptsUs=$pts,outputUs=$output,releaseUs=$released," +
            "offerUs=$offered,beginUs=$beginUs,endUs=$endUs,completed=$completed," +
            "rawPtsAgeUs=${output - pts},ptsClock=${videoPtsClock(pts, encoderId, output)}"
    }
}
