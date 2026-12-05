package com.echo.xcast.sender.diagnostics

import com.echo.xcast.sender.encode.EncodedVideo

import org.junit.Assert.*
import org.junit.Test

class VideoFrameAgeTest {
    private fun frame(pts: Long = 1_100_000, output: Long = 2_600_000, id: Long = 1_000_000, number: Long = 1) =
        EncodedVideo(emptyList(), pts, false, output + 100, id, number, output, output + 200)

    @Test fun preservesInitialUpstreamDelayInsteadOfCalibratingItAway() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "encoderId=1000000" }, { true }, lines::add)
        ages.output(frame(), 2_590_000)
        ages.report(2_600_300)
        assertTrue(lines.single().contains("ptsToOutputUs=[n=1,kept=1,p50=1500000,p95=1500000,max=1500000]"))
        assertTrue(lines.single().contains("dequeueCallUs=[n=1,kept=1,p50=10000"))
        assertTrue(lines.single().contains("outputToReleaseUs=[n=1,kept=1,p50=200"))
    }

    @Test fun rejectsWrongEpochAndFuturePtsWithoutInventingZeroLatency() {
        assertEquals("before_encoder", videoPtsClock(50_000, 1_000_000, 2_000_000))
        assertEquals("future", videoPtsClock(2_000_001, 1_000_000, 2_000_000))
        assertEquals("unknown", videoPtsClock(0, 1_000_000, 2_000_000))
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "" }, { true }, lines::add)
        ages.output(frame(pts = 100), 2_590_000)
        ages.report(2_600_300)
        assertTrue(lines.single().contains("invalidPts=1"))
        assertTrue(lines.single().contains("ptsToOutputUs=[unknown]"))
        assertTrue(lines.single().contains("rawPtsAgeUs=2599900,ptsClock=before_encoder"))
    }

    @Test fun separatesUpstreamAgeFromSendQueueAndCompletion() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(false, { "generation=4 ssrc=123" }, { true }, lines::add)
        val frame = frame().apply { offeredUs = 2_600_500 }
        ages.send(frame, 2_700_500, 2_730_500, true)
        ages.report(2_730_600)
        val line = lines.single()
        assertTrue(line.contains("generation=4 ssrc=123"))
        assertTrue(line.contains("outputToOfferUs=[n=1,kept=1,p50=500"))
        assertTrue(line.contains("offerToSendStartUs=[n=1,kept=1,p50=100000"))
        assertTrue(line.contains("sendDurationUs=[n=1,kept=1,p50=30000"))
        assertTrue(line.contains("ptsToSendEndUs=[n=1,kept=1,p50=1630500"))
        assertTrue(line.contains("ptsUs=1100000,outputUs=2600000"))
    }

    @Test fun abortedSendNeverCountsAsCompletedDelivery() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(false, { "" }, { true }, lines::add)
        ages.send(frame(), 2_700_000, 2_800_000, false)
        ages.report(2_800_001)
        assertTrue(lines.single().contains("sent=0 aborted=1"))
        assertTrue(lines.single().contains("ptsToSendEndUs=[unknown]"))
        assertTrue(lines.single().contains("completed=false"))
    }

    @Test fun liveSwitchEnablesDiagnosticsWithoutReconnecting() {
        var verbose = false
        val gate = FrameAgeReportGate { verbose }
        assertFalse(gate.due(1_000_000))
        assertFalse(gate.due(2_000_000))
        verbose = true
        assertTrue(gate.due(3_000_000))
        assertFalse(gate.due(3_500_000))
        assertTrue(gate.due(5_000_000))
        verbose = false
        assertFalse(gate.due(7_000_000))
        assertFalse(gate.due(35_000_000))
    }

    @Test fun disabledSamplingNeverBuildsFrameReportsEvenOnStop() {
        val ages = VideoFrameAgeDiagnostics(true, { error("unexpected message construction") }, { false }) { error(it) }
        repeat(120) { second ->
            val now = 2_600_000L + second * 1_000_000L
            ages.output(frame(output = now), now)
            ages.report(now + 1000)
        }
        ages.endSegment(123_000_000, "close")
    }

    @Test fun fixedWindowKeepsIntervalPeakAfterItLeavesPercentileTail() {
        val window = FrameAgeWindow()
        window.add(2_000_000)
        repeat(300) { window.add(10) }
        assertEquals("n=301,kept=256,p50=10,p95=10,max=2000000", window.summary())
        window.clear()
        assertEquals("unknown", window.summary())
    }

    @Test fun idleReportIdentifiesStaleSampleAndDoesNotRepeatOldStatistics() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "" }, { true }, lines::add)
        ages.output(frame(), 2_590_000)
        ages.report(10_000_000, "encoder_stop", force = true)
        assertTrue(lines.single().contains("sampleAgeUs=7399800"))
        ages.report(20_000_000, "encoder_stop", force = true)
        assertEquals(1, lines.size)
    }

    @Test fun periodicIdleHeartbeatKeepsSampleAgeButDoesNotInventFreshFrames() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "" }, { true }, lines::add)
        ages.output(frame(), 2_590_000)
        ages.report(2_600_300)
        ages.report(4_600_300)
        assertTrue(lines[1].contains("frames=0 sampleAgeUs=2000100"))
        assertTrue(lines[1].contains("ptsToOutputUs=[unknown]"))
    }

    @Test fun trackReportDoesNotCarryOldPeaksIntoNewGeneration() {
        val lines = mutableListOf<String>()
        var generation = 1
        val ages = VideoFrameAgeDiagnostics(false, { "generation=$generation" }, { true }, lines::add)
        ages.send(frame(), 4_000_000, 4_050_000, true)
        ages.report(4_060_000, "track_change", force = true)
        generation = 2
        ages.send(frame(5_001_000, 5_002_000, 5_000_000), 5_003_000, 5_004_000, true)
        ages.report(5_005_000, "sender_stop", force = true)
        assertTrue(lines[0].contains("generation=1"))
        assertTrue(lines[1].contains("generation=2"))
        assertTrue(lines[1].contains("ptsToSendEndUs=[n=1,kept=1,p50=3000,p95=3000,max=3000]"))
    }

    @Test fun duplicateAndRegressingPtsAreVisible() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "" }, { true }, lines::add)
        ages.output(frame(), 2_590_000)
        ages.output(frame(number = 2), 2_590_000)
        ages.output(frame(pts = 1_050_000, number = 3), 2_590_000)
        ages.report(2_700_000)
        assertTrue(lines.single().contains("duplicatePts=1 regressedPts=1"))
    }

    @Test fun noOldFrameHeartbeatAfterTrackReplacement() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(false, { "" }, { true }, lines::add)
        ages.send(frame(), 2_700_000, 2_730_000, true)
        ages.report(2_740_000)
        ages.endSegment(3_000_000, "track_change")
        ages.report(5_000_000)
        assertEquals(1, lines.size)
    }

    @Test fun emptyStartupDoesNotDelayFirstFrameReportAndNewTrackReportsImmediately() {
        val lines = mutableListOf<String>()
        val ages = VideoFrameAgeDiagnostics(true, { "" }, { true }, lines::add)
        ages.report(2_000_000)
        ages.output(frame(), 2_590_000)
        ages.report(2_600_300)
        assertEquals(1, lines.size)
        ages.endSegment(2_700_000, "track_change")
        ages.report(2_800_000)
        ages.output(frame(3_001_000, 3_002_000, 3_000_000), 3_001_000)
        ages.report(3_002_300)
        assertEquals(2, lines.size)
    }
}
