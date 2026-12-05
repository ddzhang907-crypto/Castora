package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.AdaptiveRateController
import com.echo.xcast.wire.adaptive.EncoderResponseMonitor
import com.echo.xcast.wire.adaptive.FeedbackBudget
import com.echo.xcast.wire.adaptive.MediaPacer
import com.echo.xcast.wire.adaptive.PacketTiming
import com.echo.xcast.wire.adaptive.RecoveryPressure

import org.junit.Assert.*
import org.junit.Test

class AdaptiveRateControllerTest {
    @Test fun staticScreenAndStartupTimingDoNotCollapseTheEncoderRate() {
        val c = AdaptiveRateController(1, 500000, 8000000, 4500000, 0, true)
        for (i in 1..100) {
            val now = i * 100000L
            c.feedback(feedback(i.toLong()), now, 10000)
            c.timing(PacketTiming(.1, 40000, 200000, 20), now)
            assertNull(c.tick(now, 0, 10, 300000))
        }
        assertEquals(4500000, c.bitrate)
    }
    @Test fun delayReductionConsumesFreshTimingAndDoesNotTreatAppLimitedRateAsCapacity() {
        val c = AdaptiveRateController(1, 500000, 8000000, 4500000, 0, true)
        for (i in 5..6) {
            val now = i * 100000L
            c.feedback(feedback(i.toLong()), now, 10000)
            c.timing(PacketTiming(.1, 40000, 200000, 20), now)
            c.tick(now, 0, 30, 4500000)
        }
        assertEquals(3375000, c.bitrate)
        c.feedback(feedback(7), 700000, 10000)
        assertNull(c.tick(700000, 0, 30, 4000000))
    }
    private fun feedback(sequence: Long, received: Long = 100, decode: Long = 0, window: Long = 0) =
        NetworkFeedback(1, sequence, 100, 100, received, received * 1000, decodeQueueUs = decode, playbackWindowMs = window)
    private fun controller() = AdaptiveRateController(1, 500000, 6000000, 3000000, 0)
    @Test fun staleGenerationAndDuplicateReportsCannotRepeatedlyReduceRate() {
        val c = controller()
        assertFalse(c.feedback(feedback(1).copy(generation = 2), 100000, null))
        assertTrue(c.feedback(feedback(1, 90), 200000, null))
        assertEquals(2250000, c.tick(200000, 0, 30, 3000000)!!.bitrate)
        assertFalse(c.feedback(feedback(1, 90), 400000, null))
        assertNull(c.tick(400000, 0, 30, 2000000))
        assertFalse(c.feedback(feedback(0), 600000, null))
    }
    @Test fun feedbackTimeoutFreezesThenFallsToFloorAndRequiresFreshHealth() {
        val c = controller()
        assertNull(c.tick(600000, 0, 30, 3000000))
        assertEquals("feedback_timeout", c.tick(1000000, 0, 30, 3000000)!!.reason)
        assertEquals(500000, c.bitrate)
        c.feedback(feedback(1), 1100000, 10000)
        assertNull(c.tick(1200000, 0, 30, 500000))
    }
    @Test fun staticRepeatedFramesDoNotProbeAndUnknownPlaybackIsNotStall() {
        val c = controller()
        for (i in 1..200) {
            c.feedback(feedback(i.toLong(), decode = 100000), i * 100000L, 10000)
            assertNull(c.tick(i * 100000L, 0, 10, 50000))
        }
        assertEquals(3000000, c.bitrate)
    }
    @Test fun rttMustRiseTwiceAndDecodeCongestionHasSeparateReason() {
        val c = controller()
        c.feedback(feedback(1), 100000, 10000)
        c.feedback(feedback(2), 200000, 40001)
        assertNull(c.tick(200000, 0, 30, 3000000))
        c.feedback(feedback(3), 300000, 40001)
        assertEquals("network", c.tick(400000, 0, 30, 3000000)!!.reason)
        val d = controller()
        d.feedback(feedback(1, decode = 60000, window = 500), 100000, 10000)
        d.feedback(feedback(2, decode = 60000, window = 500), 200000, 10000)
        assertEquals("decoder_backlog", d.tick(200000, 0, 30, 3000000)!!.reason)
    }
    @Test fun bandwidthEightOneEightForThirtySecondsEachConvergesAndRecovers() {
        val c = controller()
        var atDrop = 0; var atTwoSeconds = 0; var atRecovery = 0
        for (step in 1..900) {
            val now = step * 100000L
            val capacity = if (step in 301..600) 1000000L else 8000000L
            val offered = (c.bitrate + 128000L) * 5 / 4
            val delivered = if (offered > capacity) (100 * capacity / offered) else 100
            c.feedback(feedback(step.toLong(), delivered), now, if (offered > capacity) 50000 else 10000)
            c.tick(now, if (offered > capacity) 35000 else 0, 30, c.bitrate.toLong())
            if (step == 300) atDrop = c.bitrate
            if (step == 320) atTwoSeconds = c.bitrate
            if (step == 600) atRecovery = c.bitrate
        }
        assertTrue(atDrop > 3000000)
        assertTrue("two-second rate=$atTwoSeconds", atTwoSeconds <= 700000)
        assertTrue(c.bitrate > atRecovery * 2)
        assertTrue(c.bitrate <= 6000000)
    }
    @Test fun lossOneAndThreePercentDoesNotCutButFivePercentDoes() {
        for (loss in listOf(1, 3, 5)) {
            val c = controller()
            c.feedback(feedback(1, 100L - loss), 200000, null)
            val changed = c.tick(200000, 0, 30, 3000000)
            assertEquals(loss == 5, changed != null)
        }
    }
    @Test fun sharedPacerChargesHeadersAudioRetriesAndDropsIdleCredit() {
        val pacer = MediaPacer(500000, 128000)
        assertEquals(785000L, pacer.bitrate)
        repeat(4) { pacer.sent(1200, 0) }
        val video = pacer.waitUs(0)
        assertEquals(4 * (1228 * 8000000L / 785000) - 5000, video)
        pacer.sent(400, 0); assertTrue(pacer.waitUs(0) > video)
        assertEquals(0L, pacer.waitUs(1000000))
        repeat(4) { pacer.sent(1200, 1000000) }; assertEquals(video, pacer.waitUs(1000000))
        pacer.update(1000000); assertEquals(1410000L, pacer.bitrate)
    }
    @Test fun pacedBurstsHaveBoundedCreditAndCannotMultiplySustainedBandwidth() {
        val pacer = MediaPacer(500000, 128000)
        var now = 0L
        repeat(1000) {
            now += pacer.waitUs(now)
            pacer.sent(1200, now)
        }
        val expected = 1000 * (1228 * 8000000L / 785000)
        assertEquals(expected - 5000, now + pacer.waitUs(now))
    }
    @Test fun feedbackBudgetBoundsFloodAndReservesUrgentRecovery() {
        val budget = FeedbackBudget(.04, 500000)
        var bytes = 0
        for (ms in 0..10000) if (budget.allow(100, ms * 1000L, urgent = true)) bytes += 128
        assertTrue(bytes <= 25300)
        assertTrue(bytes > 24000)
    }
    @Test fun ignoredEncoderNeedsSustainedExcessOutputAndQueueGrowth() {
        val monitor = EncoderResponseMonitor()
        assertFalse(monitor.unresponsive(0, 1000000, 3000000, 40000))
        assertFalse(monitor.unresponsive(1000000, 1000000, 3000000, 40000))
        assertTrue(monitor.unresponsive(2000000, 1000000, 3000000, 40000))
        assertFalse(monitor.unresponsive(2100000, 1000000, 3000000, 0))
        assertFalse(monitor.unresponsive(5000000, 1000000, 1000000, 40000))
    }
    @Test fun repeatedFailedRecoveryWindowsRemainPressureAcrossEmptyQueues() {
        val recovery = RecoveryPressure()
        recovery.failed(500_000); recovery.failed(1_000_000)
        assertFalse(recovery.active(1_000_000))
        recovery.failed(1_500_000)
        assertTrue(recovery.active(1_500_000))
        assertTrue(recovery.active(2_000_000))
        assertFalse(recovery.active(3_500_001))
        recovery.healthy()
        assertFalse(recovery.active(2_000_000))
        recovery.failed(4_000_000); recovery.failed(7_000_000); recovery.failed(10_000_000)
        assertFalse(recovery.active(10_000_000))
    }
}
