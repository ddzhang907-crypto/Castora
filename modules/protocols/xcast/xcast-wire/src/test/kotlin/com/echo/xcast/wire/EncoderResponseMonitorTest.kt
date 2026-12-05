package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.EncoderResponseMonitor

import org.junit.Assert.*
import org.junit.Test

class EncoderResponseMonitorTest {
    @Test fun shortSceneBurstReassertsTargetOnceAndRecoversWithoutRebuild() {
        val monitor = EncoderResponseMonitor(tolerateBursts = true)
        var refreshes = 0
        for (at in 0L..2_800_000L step 100_000) {
            assertFalse(monitor.unresponsive(at, 5_780_000, 22_201_312, 600_000))
            if (monitor.refreshRecommended) refreshes++
        }
        assertEquals(1, refreshes)
        // Production recovers; the queued tail may take longer to drain.
        for (at in 2_900_000L..6_000_000L step 100_000) {
            assertFalse(monitor.unresponsive(at, 5_780_000, 5_000_000, 300_000))
            assertFalse(monitor.refreshRecommended)
        }
    }

    @Test fun genuineContinuousOvershootStillRequestsRebuildAfterFiveSeconds() {
        val monitor = EncoderResponseMonitor(tolerateBursts = true)
        for (at in 0L..4_900_000L step 100_000)
            assertFalse(monitor.unresponsive(at, 5_780_000, 17_571_872, 600_000))
        assertTrue(monitor.unresponsive(5_000_000, 5_780_000, 17_571_872, 600_000))
        assertFalse(monitor.refreshRecommended)
    }

    @Test fun drainedQueueEndsOvershootEpisodeEvenWithHighProduction() {
        val monitor = EncoderResponseMonitor(tolerateBursts = true)
        assertFalse(monitor.unresponsive(0, 5_000_000, 10_000_000, 400_000))
        assertFalse(monitor.unresponsive(2_000_000, 5_000_000, 10_000_000, 400_000))
        assertTrue(monitor.refreshRecommended)
        assertFalse(monitor.unresponsive(4_900_000, 5_000_000, 10_000_000, 0))
        assertFalse(monitor.refreshRecommended)
        assertFalse(monitor.unresponsive(5_000_000, 5_000_000, 10_000_000, 400_000))
        assertFalse(monitor.unresponsive(7_000_000, 5_000_000, 10_000_000, 400_000))
        assertFalse(monitor.unresponsive(9_900_000, 5_000_000, 10_000_000, 400_000))
        assertTrue(monitor.unresponsive(10_000_000, 5_000_000, 10_000_000, 400_000))
    }

    @Test fun newTargetGetsFullObservationAndCompatibilityKeepsOriginalLimit() {
        val monitor = EncoderResponseMonitor(tolerateBursts = true)
        assertFalse(monitor.unresponsive(0, 8_000_000, 20_000_000, 400_000))
        assertFalse(monitor.unresponsive(2_000_000, 8_000_000, 20_000_000, 400_000))
        assertFalse(monitor.unresponsive(4_000_000, 6_800_000, 20_000_000, 400_000))
        assertFalse(monitor.refreshRecommended)
        assertFalse(monitor.unresponsive(6_000_000, 6_800_000, 20_000_000, 400_000))
        assertFalse(monitor.unresponsive(8_900_000, 6_800_000, 20_000_000, 400_000))
        assertTrue(monitor.unresponsive(9_000_000, 6_800_000, 20_000_000, 400_000))
        val old = EncoderResponseMonitor()
        assertFalse(old.unresponsive(0, 8_000_000, 20_000_000, 400_000))
        assertTrue(old.unresponsive(2_000_000, 8_000_000, 20_000_000, 400_000))
        assertFalse(old.refreshRecommended)
    }

    @Test fun delayedEvaluationCannotReapplyAndRebuildInTheSameTick() {
        val monitor = EncoderResponseMonitor(tolerateBursts = true)
        assertFalse(monitor.unresponsive(0, 5_000_000, 20_000_000, 400_000))
        assertFalse(monitor.unresponsive(5_000_000, 5_000_000, 20_000_000, 400_000))
        assertTrue(monitor.refreshRecommended)
        assertFalse(monitor.unresponsive(7_900_000, 5_000_000, 20_000_000, 400_000))
        assertTrue(monitor.unresponsive(8_000_000, 5_000_000, 20_000_000, 400_000))
    }
}
