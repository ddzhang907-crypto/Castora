package com.echo.xcast.sender.capture

import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureDisplaySizeTest {
    @Test fun staleDisplayInfoFollowsCommittedOrientation() {
        assertEquals(3200 to 1440, CaptureDisplaySize.oriented(1440, 3200, true))
        assertEquals(1440 to 3200, CaptureDisplaySize.oriented(3200, 1440, false))
    }
    @Test fun currentInfoDoesNotRotateTwiceAndNaturalLandscapeIsSupported() {
        assertEquals(3200 to 1440, CaptureDisplaySize.oriented(3200, 1440, true))
        assertEquals(1200 to 1920, CaptureDisplaySize.oriented(1920, 1200, false))
        assertEquals(1440 to 3200, CaptureDisplaySize.oriented(1440, 3200, null))
    }
}
