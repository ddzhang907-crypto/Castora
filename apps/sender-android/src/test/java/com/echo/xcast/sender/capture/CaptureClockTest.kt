package com.echo.xcast.sender.capture

import org.junit.Assert.*
import org.junit.Test

class CaptureClockTest {
    @Test fun frameClockUsesCaptureTimestampInsteadOfSendTime() {
        val clock = CaptureClock(48_000)
        clock.update(48_000, 2_000_000, 2_010_000)
        assertEquals(1_000_000, clock.timeUs(0))
        assertEquals(1_021_333, clock.timeUs(1024))
        assertTrue(clock.precise)
    }
    @Test fun unavailableTimestampHasBoundedFallbackAndNeverRegresses() {
        val clock = CaptureClock(48_000)
        clock.fallback(480, 1_010_000)
        assertEquals(1_000_000, clock.timeUs(0))
        clock.update(480, 990_000, 1_010_000)
        assertEquals(1_000_001, clock.timeUs(480))
        clock.update(480, 5_000_000, 1_010_000)
        assertEquals(1_000_002, clock.timeUs(481))
    }
    @Test fun encodedAuCanUseCorrectedSourceClockWithoutClampingToNewerCodecInput() {
        val clock = CaptureClock(48_000)
        clock.fallback(1024, 1_021_333)
        clock.timeUs(0)
        clock.timeUs(2048)
        clock.update(4800, 1_040_000, 1_100_000)
        assertEquals(940_000L, clock.estimateUs(0))
        assertEquals(961_333L, clock.estimateUs(1024))
        assertTrue(clock.timeUs(2048) > 1_040_000)
    }
}
