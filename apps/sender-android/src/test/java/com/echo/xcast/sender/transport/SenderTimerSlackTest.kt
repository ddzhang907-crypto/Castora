package com.echo.xcast.sender.transport

import org.junit.Assert.*
import org.junit.Test

class SenderTimerSlackTest {
    @Test fun restoresFineWaitsAfterBackgroundProfileChangesAndRestoresOnClose() {
        var slack = 40_000_000L
        var reads = 0
        val writes = mutableListOf<Long>()
        val guard = SenderTimerSlack({ reads++; slack }, { writes += it; slack = it })
        guard.refresh(0)
        assertEquals(50_000L, slack)
        repeat(1000) { guard.refresh(it.toLong()) }
        assertEquals(2, reads)
        slack = 40_000_000
        guard.refresh(200_000)
        assertEquals(50_000L, slack)
        guard.close()
        assertEquals(40_000_000L, slack)
        assertEquals(listOf(50_000L, 50_000L, 40_000_000L), writes)
    }

    @Test fun alreadyPreciseTimersAndNewerShutdownProfileArePreserved() {
        var slack = 1L
        val writes = mutableListOf<Long>()
        val guard = SenderTimerSlack({ slack }, { writes += it; slack = it })
        guard.refresh(0)
        assertTrue(writes.isEmpty())
        slack = 40_000_000
        guard.refresh(200_000)
        assertEquals(listOf(50_000L), writes)
        slack = 30_000_000
        guard.close()
        assertEquals(30_000_000L, slack)
    }

    @Test fun unsupportedDeviceDoesNotAbortCastingOrRetryOnEveryPacket() {
        var reads = 0
        val log = mutableListOf<String>()
        val guard = SenderTimerSlack({ reads++; throw SecurityException() }, {}, log::add)
        repeat(1000) { guard.refresh(it * 200_000L) }
        guard.close()
        assertEquals(1, reads)
        assertEquals(1, log.size)
        assertTrue(log.single().contains("unavailable=SecurityException"))
    }
}
