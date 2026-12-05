package com.echo.xcast.realtime.sync

import org.junit.Assert.*
import org.junit.Test

class BoundedAvClockTest {
    @Test fun absentOrStaleAudioNeverDelaysVideo() {
        val clock = BoundedAvClock()
        assertEquals(0L, clock.videoDelayUs(1_000_000, 5_000_000))
        clock.audioWritten(1_000_000, 50_000, 5_000_000)
        assertNull(clock.skewUs(1_200_000, 5_150_001))
        clock.clear()
        assertEquals(0L, clock.videoDelayUs(1_000_000, 5_000_000))
    }

    @Test fun sourcePtsAndLocalQueueEstimateBoundEveryDisplayRequestToFortyMilliseconds() {
        val clock = BoundedAvClock()
        clock.audioWritten(1_000_000, 60_000, 5_000_000)
        assertEquals(60_000L, clock.skewUs(1_000_000, 5_000_000))
        assertEquals(25_000L, clock.videoDelayUs(1_000_000, 5_020_000))
        // No accumulated offset or frame queue: each request is relative to now.
        repeat(1000) { i ->
            clock.audioWritten(1_000_000 + i * 20_000L, 60_000, 5_000_000 + i * 20_000L)
            assertEquals(40_000L, clock.videoDelayUs(1_000_000 + i * 20_000L, 5_000_000 + i * 20_000L))
        }
    }

    @Test fun videoBehindOrWithinToleranceRendersImmediately() {
        val clock = BoundedAvClock()
        clock.audioWritten(1_000_000, 0, 5_000_000)
        assertEquals(0L, clock.videoDelayUs(900_000, 5_000_000))
        assertEquals(0L, clock.videoDelayUs(1_015_000, 5_000_000))
        assertEquals(0L, clock.videoDelayUs(2_000_000, 5_000_000))
        clock.audioWritten(1_000_000, 150_001, 5_000_000)
        assertNull(clock.skewUs(1_000_000, 5_000_000))
    }
}
