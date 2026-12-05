package com.echo.xcast.api

import org.junit.Assert.*
import org.junit.Test

class ReceiverVideoPolicyTest {
    @Test fun independentSwitchesKeepAvcFallbackAndPreservePortraitBounds() {
        val old = ReceiverVideoPolicy(ReceiverVideoQuality.CLEAR)
        assertTrue(old.allows("video/avc", 1920, 1080, 60))
        assertFalse(old.allows("video/hevc", 1920, 1080, 30))
        assertFalse(old.allows("video/avc", 3840, 2160, 30))
        assertTrue(old.copy(hevcEnabled = true).allows("video/hevc", 1080, 1920, 60))
        assertTrue(old.copy(uhdEnabled = true).allows("video/avc", 2160, 3840, 60))
        val all = old.copy(hevcEnabled = true, uhdEnabled = true)
        assertTrue(all.allows("video/hevc", 3840, 2160, 60))
        assertFalse(all.allows("video/hevc", 4096, 2160, 30))
        assertFalse(all.copy(quality = ReceiverVideoQuality.SMOOTH).allows("video/hevc", 1920, 1080, 30))
        assertFalse(old.uhdEnabled)
    }

    @Test fun normalIsDefaultAndQualityNeverChangesIndependentSwitches() {
        assertEquals(ReceiverVideoQuality.NORMAL, ReceiverVideoPolicy().quality)
        for (quality in ReceiverVideoQuality.entries) for (hevc in listOf(false, true)) for (uhd in listOf(false, true)) {
            val policy = ReceiverVideoPolicy(quality, hevc, uhd)
            val ceiling = when {
                quality == ReceiverVideoQuality.SMOOTH -> 1280
                quality == ReceiverVideoQuality.CLEAR && uhd -> 3840
                else -> 1920
            }
            for ((w, h) in listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160)) {
                assertEquals(w <= ceiling, policy.allows("video/avc", w, h, 60))
                assertEquals(hevc && w <= ceiling, policy.allows("video/hevc", h, w, 60))
            }
            assertFalse(policy.allows("video/avc", 1280, 720, 61))
            assertEquals(hevc, policy.copy(quality = ReceiverVideoQuality.NORMAL).hevcEnabled)
            assertEquals(uhd, policy.copy(quality = ReceiverVideoQuality.NORMAL).uhdEnabled)
        }
    }
}
