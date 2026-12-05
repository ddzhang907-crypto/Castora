package com.echo.xcast.common.android

import org.junit.Assert.*
import org.junit.Test

class HardwareVideoDecodersTest {
    @Test fun modernPlatformsRequireExplicitHardwareFlagsInsteadOfNameInference() {
        assertTrue(HardwareVideoDecoders.isAllowed(29, "new.vendor.decoder", true, false))
        assertTrue(HardwareVideoDecoders.isAllowed(37, "new.vendor.decoder", true, false))
        assertFalse(HardwareVideoDecoders.isAllowed(34, "OMX.vendor.avc.decoder", false, true))
        assertFalse(HardwareVideoDecoders.isAllowed(34, "OMX.vendor.avc.decoder", false, false))
        assertFalse(HardwareVideoDecoders.isAllowed(34, "OMX.vendor.avc.decoder", true, true))
    }
    @Test fun oldPlatformsUseTheSharedNamePolicyWithoutRequiringModernFlags() {
        for (api in 24..28) {
            assertTrue(HardwareVideoDecoders.isAllowed(api, "OMX.hisi.video.decoder.avc", false, false))
            assertTrue(HardwareVideoDecoders.isAllowed(api, "c2.qti.hevc.decoder", false, false))
            assertFalse(HardwareVideoDecoders.isAllowed(api, "OMX.google.h264.decoder", true, false))
            assertFalse(HardwareVideoDecoders.isAllowed(api, "unknown", true, false))
        }
    }

    @Test fun croppedVideoUsesRoundedUpAllocationSize() {
        assertEquals(512, HardwareVideoDecoders.alignedDimension(500, 16))
        assertEquals(1080, HardwareVideoDecoders.alignedDimension(1080, 2))
        assertEquals(1088, HardwareVideoDecoders.alignedDimension(1080, 16))
        assertEquals(1920, HardwareVideoDecoders.alignedDimension(1920, 16))
    }

    @Test fun invalidOrOverflowingAllocationSizesAreRejected() {
        assertNull(HardwareVideoDecoders.alignedDimension(0, 16))
        assertNull(HardwareVideoDecoders.alignedDimension(-1, 16))
        assertNull(HardwareVideoDecoders.alignedDimension(500, 0))
        assertNull(HardwareVideoDecoders.alignedDimension(500, -1))
        assertNull(HardwareVideoDecoders.alignedDimension(Int.MAX_VALUE, 16))
        assertEquals(Int.MAX_VALUE, HardwareVideoDecoders.alignedDimension(Int.MAX_VALUE, 1))
    }
}
