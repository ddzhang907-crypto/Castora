package com.echo.xcast.sender.diagnostics

import com.echo.xcast.sender.encode.EncodedVideo

import org.junit.Assert.*
import org.junit.Test

class SenderDiagnosticsTest {
    @Test fun switchCanChangeDuringSessionWithoutPollingForEveryPacket() {
        var reads = 0
        var requested = false
        val gate = LiveDiagnosticSwitch { reads++; requested }
        assertFalse(gate.poll(10))
        requested = true
        repeat(1000) { assertFalse(gate.poll(100 + it.toLong())) }
        assertEquals(1, reads)
        assertTrue(gate.poll(1_000_010))
        assertTrue(gate.enabled)
        assertEquals(1L, gate.revision)
        requested = false
        assertFalse(gate.poll(1_000_020))
        assertTrue(gate.poll(2_000_010))
        assertFalse(gate.enabled)
        assertEquals(2L, gate.revision)
    }

    private fun frame(number: Long = 1, key: Boolean = false) =
        EncodedVideo(listOf(ByteArray(100)), 10_000, key, 20_000, 1, number, 19_000, 20_000)

    @Test fun separatesPacingWakeupAndSocketCostsOfTheSameAttempt() {
        val stats = SenderWorkDiagnostics()
        stats.record(frame(), 1_020_000, 1_070_000, true, "grace_local", 30_000, 120, 1,
            20_000, 28_000, 10_000, 4000, 2000)
        val line = stats.summary(1_080_000)
        assertTrue(line.contains("parkOvershootUs=[n=1,kept=1,p50=8000"))
        assertTrue(line.contains("enqueueAgeUs=1000000,elapsedUs=50000,predictedSendUs=30000"))
        assertTrue(line.contains("maintenanceUs=10000,videoSendCallUs=4000,socketUs=2000"))
        assertTrue(line.contains("graceLocal=1 graceRecovery=0"))
        assertTrue(line.contains("sampleAgeUs=10000,admission=grace_local,completed=true"))
    }

    @Test fun failedAndRejectedAttemptsAreNotCountedAsCompletedFrames() {
        val stats = SenderWorkDiagnostics()
        stats.record(frame(key = true), 30_000, 31_000, false, "rejected", 70_000, 120, 0, 0, 0, 0, 0, 0)
        val line = stats.summary(40_000)
        assertTrue(line.contains("frames=1 completed=0 aborted=1 keys=1 packets=0"))
        assertTrue(line.contains("rejected=1"))
        assertTrue(line.contains("admission=rejected,completed=false"))
    }

    @Test fun resetDoesNotCarryOldSamplesIntoReenabledOrReplacementTrackWindow() {
        val stats = SenderWorkDiagnostics()
        stats.record(frame(), 30_000, 50_000, true, "recovery", 10_000, 120, 1, 5000, 6000, 1000, 500, 200)
        stats.clear()
        val line = stats.summary(60_000)
        assertTrue(line.contains("frames=0 completed=0 aborted=0"))
        assertTrue(line.contains("recovery=0 graceLocal=0 graceRecovery=0"))
        assertTrue(line.contains("sampleAgeUs=unknown"))
        assertTrue(line.contains("elapsedUs=[unknown]"))
        assertTrue(line.contains("longest=[unknown]"))
    }

    @Test fun rollingPercentilesKeepIntervalPeakAndLongestAttemptIdentity() {
        val stats = SenderWorkDiagnostics()
        stats.record(frame(1), 30_000, 1_030_000, false, "grace_recovery", 900_000, 120, 1, 0, 0, 0, 0, 0)
        repeat(300) {
            stats.record(frame(it + 2L), 2_000_000, 2_000_010, true, "normal", 10, 120, 1, 0, 0, 0, 0, 0)
        }
        val line = stats.summary(3_000_000)
        assertTrue(line.contains("elapsedUs=[n=301,kept=256,p50=10,p95=10,max=1000000]"))
        assertTrue(line.contains("longest=[encoderId=1,frame=1,"))
        assertTrue(line.contains("graceRecovery=1"))
        assertTrue(line.contains("admission=grace_recovery,completed=false"))
    }

    @Test fun legacyUnknownPredictionAndEarlyWakeupDoNotInventNegativeDurations() {
        val stats = SenderWorkDiagnostics()
        stats.record(frame(), 30_000, 31_000, true, "legacy", -1, 0, 1, 1000, 500, 0, 100, 50)
        val line = stats.summary(32_000)
        assertTrue(line.contains("predictedSendUs=[unknown]"))
        assertTrue(line.contains("parkOvershootUs=[n=1,kept=1,p50=0"))
        assertTrue(line.contains("requestedParkUs=1000,actualParkUs=500"))
    }
}
