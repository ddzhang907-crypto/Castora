package com.echo.xcast.sender.capture

import org.junit.Assert.*
import org.junit.Test

class CaptureFreshnessTest {
    @Test fun slowHardwareMixerDoesNotCausePermanentSilenceButBacklogStillExpires() {
        val fresh = CaptureFreshness()
        assertTrue(fresh.stale(910_000, 1_000_000, 10_000))
        fresh.drained(920_000, 1_000_000)
        assertFalse(fresh.stale(940_000, 1_030_000, 10_000))
        assertTrue(fresh.stale(940_000, 1_100_000, 10_000))
        fresh.drained(1_040_000, 1_060_000)
        assertTrue(fresh.stale(1_000_000, 1_080_000, 10_000))
    }
}
