package com.echo.xcast.sender.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class DevicePresentationTest {
    @Test fun disconnectedSelectionCannotKeepStaleStatus() {
        for (operation in DevicePhase.entries) {
            assertEquals(DevicePhase.IDLE, devicePhase(false, true, true, operation))
        }
    }

    @Test fun pendingOperationsTakePriorityUntilSessionHasStopped() {
        assertEquals(DevicePhase.STOPPING, devicePhase(true, true, true, DevicePhase.STOPPING))
        assertEquals(DevicePhase.CONNECTING, devicePhase(true, false, false, DevicePhase.CONNECTING))
        assertEquals(DevicePhase.CASTING, devicePhase(true, true, true, DevicePhase.READY))
    }

    @Test fun failureIsRetryableAndSuccessfulProbeClearsIt() {
        assertEquals(DevicePhase.FAILED, devicePhase(true, false, false, DevicePhase.FAILED))
        assertEquals(DevicePhase.READY, devicePhase(true, true, false, DevicePhase.FAILED))
    }
}
