package com.echo.xcast.sender.diagnostics

import com.echo.xcast.sender.encode.EncodedVideo

/** Send-worker owned. Property reads are bounded even when maintain() runs for every RTP packet. */
internal class LiveDiagnosticSwitch(private val readEnabled: () -> Boolean) {
    var enabled = false
        private set
    var revision = 0L
        private set
    private var nextPollUs = 0L

    fun poll(nowUs: Long): Boolean {
        if (nowUs < nextPollUs) return false
        nextPollUs = nowUs + 1_000_000
        val next = readEnabled()
        if (next == enabled) return false
        enabled = next
        revision++
        return true
    }
}

/** Completed attempts only; no packet logging, payload retention, or transport decisions. */
internal class SenderWorkDiagnostics {
    private val names = listOf("elapsedUs", "requestedParkUs", "actualParkUs", "parkOvershootUs",
        "maintenanceUs", "videoSendCallUs", "socketUs", "predictedSendUs")
    private val windows = names.map { FrameAgeWindow() }
    private var frames = 0L
    private var completed = 0L
    private var keyFrames = 0L
    private var packets = 0L
    private var graceLocal = 0L
    private var graceRecovery = 0L
    private var recovery = 0L
    private var rejected = 0L
    private var requestedTotal = 0L
    private var actualTotal = 0L
    private var socketTotal = 0L
    private var longestElapsed = -1L
    private var lastEndUs = 0L
    private val longest = LongArray(15)
    private var longestAdmission = "unknown"
    private var longestCompleted = false

    fun record(frame: EncodedVideo, beginUs: Long, endUs: Long, done: Boolean, admission: String,
        predictedUs: Long, wireBytes: Long, packetCount: Long, requestedParkUs: Long, actualParkUs: Long,
        maintenanceUs: Long, videoSendCallUs: Long, socketUs: Long) {
        val elapsed = endUs - beginUs
        frames++; if (done) completed++; if (frame.keyFrame) keyFrames++
        packets += packetCount
        when (admission) {
            "grace_local" -> graceLocal++
            "grace_recovery" -> graceRecovery++
            "recovery" -> recovery++
            "rejected" -> rejected++
        }
        windows[0].add(elapsed)
        windows[1].add(requestedParkUs)
        windows[2].add(actualParkUs)
        windows[3].add((actualParkUs - requestedParkUs).coerceAtLeast(0))
        windows[4].add(maintenanceUs)
        windows[5].add(videoSendCallUs)
        windows[6].add(socketUs)
        windows[7].add(predictedUs)
        requestedTotal += requestedParkUs; actualTotal += actualParkUs; socketTotal += socketUs
        lastEndUs = endUs
        if (elapsed > longestElapsed) {
            longestElapsed = elapsed
            longest[0] = frame.encoderId; longest[1] = frame.encoderFrame
            longest[2] = frame.size.toLong(); longest[3] = wireBytes
            longest[4] = beginUs - frame.enqueuedUs; longest[5] = elapsed
            longest[6] = predictedUs; longest[7] = requestedParkUs; longest[8] = actualParkUs
            longest[9] = maintenanceUs; longest[10] = videoSendCallUs; longest[11] = socketUs
            longest[12] = packetCount; longest[13] = if (frame.keyFrame) 1 else 0; longest[14] = endUs
            longestAdmission = admission; longestCompleted = done
        }
    }

    fun summary(nowUs: Long): String {
        val detail = if (frames == 0L) "unknown" else
            "encoderId=${longest[0]},frame=${longest[1]},bytes=${longest[2]},wireBytes=${longest[3]}," +
                "enqueueAgeUs=${longest[4]},elapsedUs=${longest[5]},predictedSendUs=${longest[6]}," +
                "requestedParkUs=${longest[7]},actualParkUs=${longest[8]},maintenanceUs=${longest[9]}," +
                "videoSendCallUs=${longest[10]},socketUs=${longest[11]},packets=${longest[12]}," +
                "key=${longest[13]},sampleAgeUs=${nowUs - longest[14]},admission=$longestAdmission,completed=$longestCompleted"
        return "frames=$frames completed=$completed aborted=${frames - completed} keys=$keyFrames packets=$packets " +
            "recovery=$recovery graceLocal=$graceLocal graceRecovery=$graceRecovery rejected=$rejected " +
            "sampleAgeUs=${if (lastEndUs == 0L) "unknown" else nowUs - lastEndUs} " +
            "requestedParkTotalUs=$requestedTotal actualParkTotalUs=$actualTotal socketTotalUs=$socketTotal " +
            names.indices.joinToString(" ") { "${names[it]}=[${windows[it].summary()}]" } +
            " longest=[$detail]"
    }

    fun clear() {
        windows.forEach { it.clear() }
        frames = 0; completed = 0; keyFrames = 0; packets = 0
        graceLocal = 0; graceRecovery = 0; recovery = 0; rejected = 0
        requestedTotal = 0; actualTotal = 0; socketTotal = 0; longestElapsed = -1; lastEndUs = 0
    }
}
