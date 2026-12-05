package com.echo.xcast.wire

import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class ControlIdleTimeoutTest {
    @Test fun firstThirtySecondsOnlyMarksSuspectAndSecondWindowExpires() {
        val states = mutableListOf<ControlIdleTimeout.State>()
        val timeout = ControlIdleTimeout(0, changed = states::add)
        assertEquals(1, timeout.remainingMs(29_999))
        assertEquals(30_000, timeout.remainingMs(30_000))
        assertEquals(ControlIdleTimeout.State.SUSPECT, timeout.state)
        assertEquals(1, timeout.remainingMs(59_999))
        assertThrows(SocketTimeoutException::class.java) { timeout.remainingMs(60_000) }
        assertEquals(listOf(ControlIdleTimeout.State.SUSPECT, ControlIdleTimeout.State.EXPIRED), states)
        assertThrows(SocketTimeoutException::class.java) { timeout.received(60_001) }
    }

    @Test fun validResponseDuringGraceRestoresBothWindowsAndOnlyLogsTransitions() {
        val states = mutableListOf<ControlIdleTimeout.State>()
        val timeout = ControlIdleTimeout(0, changed = states::add)
        for (now in 30_000L..45_000L step 100) timeout.remainingMs(now)
        timeout.received(45_000)
        assertEquals(ControlIdleTimeout.State.HEALTHY, timeout.state)
        assertEquals(30_000, timeout.remainingMs(45_000))
        assertEquals(1, timeout.remainingMs(74_999))
        assertEquals(30_000, timeout.remainingMs(75_000))
        assertEquals(1, timeout.remainingMs(104_999))
        assertThrows(SocketTimeoutException::class.java) { timeout.remainingMs(105_000) }
        assertEquals(listOf(ControlIdleTimeout.State.SUSPECT, ControlIdleTimeout.State.HEALTHY,
            ControlIdleTimeout.State.SUSPECT, ControlIdleTimeout.State.EXPIRED), states)
    }

    @Test fun lateWatchdogDoesNotGrantAnExtraWindow() {
        val timeout = ControlIdleTimeout(1000)
        assertEquals(1000, timeout.remainingMs(60_000))
        assertThrows(SocketTimeoutException::class.java) { timeout.remainingMs(61_000) }
    }
}
