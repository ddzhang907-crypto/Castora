package com.echo.xcast.miracast.wire

import org.junit.Assert.*
import org.junit.Test

class ExtendedVideoFormatsTest {
    @Test fun r2FhdNativeRetainsUhdCapabilitiesAndAcceptsUhdSelection() {
        val avc = WfdVideoMode("video/avc", 2, 1920, 1080, 60)
        val avc30 = avc.copy(width = 3840, height = 2160, fps = 30)
        val formats = ExtendedVideoFormats(listOf(avc, avc30,
            avc.copy(mime = "video/hevc", profile = 1), uhd.copy(fps = 30), uhd))
        assertEquals("20 01 02 0040 000000080100 000000000000 000000000000 00 0000 0000 00, " +
            "02 01 0010 000000280100 000000000000 000000000000 00 0000 0000 00 00", formats.encode(true))
        assertEquals(uhd, formats.select("00 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", true))
        assertEquals("0090", requireNotNull(formats.encode(false)).substringBefore(' '))
    }
    @Test fun r2NativePrefersSharedUhd30WithoutRemovingHevcUhd60() {
        val avc30 = WfdVideoMode("video/avc", 2, 3840, 2160, 30)
        val hevc30 = avc30.copy(mime = "video/hevc", profile = 1)
        val formats = ExtendedVideoFormats(listOf(avc30, hevc30, uhd))
        assertEquals("4c 01 02 0040 000000080000 000000000000 000000000000 00 0000 0000 00, " +
            "02 01 0010 000000280000 000000000000 000000000000 00 0000 0000 00 00", formats.encode(true))
        assertEquals(uhd, formats.select("00 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", true))
        assertEquals("0090", requireNotNull(formats.encode(false)).substringBefore(' '))
    }
    @Test fun r2NativeFallsBackToAdvertisedModeWhenCodecsHaveNoSharedTiming() {
        val avc = WfdVideoMode("video/avc", 2, 1920, 1080, 60)
        assertEquals("54", requireNotNull(ExtendedVideoFormats(listOf(avc, uhd)).encode(true)).substringBefore(' '))
    }
    @Test fun r2NativeUsesTwoTableBitsFromWfd21Table74() {
        // Fixed wire values from Tables 71/74, independently of the encoder's shifts.
        val cases = listOf(
            WfdVideoMode("video/hevc", 1, 1920, 1080, 60) to "20",
            WfdVideoMode("video/hevc", 1, 3840, 2160, 30) to "4c",
            WfdVideoMode("video/hevc", 1, 3840, 2160, 60) to "54"
        )
        for ((mode, native) in cases) {
            val encoded = requireNotNull(ExtendedVideoFormats(listOf(mode)).encode(true))
            assertEquals(native, encoded.substringBefore(' '))
        }
    }
    @Test fun capturedWindowsHevcLevel51SelectionIs1080p60WithinAdvertised4kModes() {
        val fullHd = WfdVideoMode("video/hevc", 1, 1920, 1080, 60)
        val formats = ExtendedVideoFormats(listOf(fullHd, uhd))
        // Actual Windows M4: level is the negotiated ceiling, CEA bit 8 is the selected mode.
        val selection = "00 02 01 0010 000000000100 000000000000 000000000000 00 0000 0000 00 00"
        assertEquals(fullHd, formats.select(selection, true))
        assertEquals(uhd, formats.select("a8 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", true))
        assertThrows(IllegalArgumentException::class.java) {
            formats.select(selection.replace("00 02 01", "00 02 02"), true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ExtendedVideoFormats(listOf(fullHd)).select(
                "a8 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", true)
        }
    }
    @Test fun qhdUsesProtocolSpecificVesaMasksAndNativeType() {
        for (mime in listOf("video/avc", "video/hevc")) for (fps in listOf(30, 60)) {
            val qhd = WfdVideoMode(mime, 1, 2560, 1440, fps)
            val formats = ExtendedVideoFormats(listOf(qhd))
            for (r2 in listOf(true, false)) {
                val encoded = requireNotNull(formats.encode(r2))
                val f = encoded.split(' ')
                val index = if (r2) { if (fps == 60) 31 else 30 } else { if (fps == 60) 30 else 29 }
                val native = if (r2) { if (fps == 60) "7d" else "79" }
                    else { if (fps == 60) "00f1" else "00e9" }
                assertEquals(native, f[0])
                assertEquals(0L, f[4].toLong(16))
                assertEquals(1L shl index, f[5].toLong(16))
                val level = if (mime == "video/avc") { if (fps == 60) 7 else 5 }
                    else if (r2) { if (fps == 60) 4 else 3 } else { if (fps == 60) 6 else 5 }
                assertEquals(1 shl level, f[3].toInt(16))
                assertEquals(qhd, formats.select(encoded, r2))
                fun changed(at: Int, value: String) = f.toMutableList().also { it[at] = value }.joinToString(" ")
                val size = if (r2) 12 else 10
                for (bad in listOf(changed(4, "1".padStart(size, '0')),
                    changed(5, (3L shl (index - 1)).toString(16).padStart(size, '0')),
                    changed(5, (1L shl (index - 1)).toString(16).padStart(size, '0')),
                    changed(3, "0001"), changed(6, "1".padStart(if (r2) 12 else 8, '0'))))
                    assertThrows(IllegalArgumentException::class.java) { formats.select(bad, r2) }
            }
        }
    }

    @Test fun mixedCeaAndVesaAdvertisementAcceptsOnlyOneAdvertisedSelection() {
        val qhd = WfdVideoMode("video/hevc", 1, 2560, 1440, 30)
        val formats = ExtendedVideoFormats(listOf(uhd, qhd))
        for (r2 in listOf(true, false)) {
            val f = requireNotNull(formats.encode(r2)).split(' ')
            assertTrue(f[4].toLong(16) != 0L && f[5].toLong(16) != 0L)
            assertEquals(qhd, formats.select(requireNotNull(ExtendedVideoFormats(listOf(qhd)).encode(r2)), r2))
            assertEquals(uhd, formats.select(requireNotNull(ExtendedVideoFormats(listOf(uhd)).encode(r2)), r2))
            assertThrows(IllegalArgumentException::class.java) { formats.select(f.joinToString(" "), r2) }
        }
    }
    private val uhd = WfdVideoMode("video/hevc", 1, 3840, 2160, 60)
    @Test fun r2AndMicrosoftHaveIndependentGrammarAndCeaTables() {
        val formats = ExtendedVideoFormats(listOf(uhd))
        assertEquals("54 02 01 0010 000000200000 000000000000 000000000000 00 0000 0000 00 00", formats.encode(true))
        assertEquals("0090 00 0004 0040 0000040000 0000000000 00000000 00 0000 0000 00 none none", formats.encode(false))
        assertEquals(uhd, formats.select(requireNotNull(formats.encode(true)), true))
        assertEquals(uhd, formats.select(requireNotNull(formats.encode(false)), false))
        assertThrows(IllegalArgumentException::class.java) { formats.select(requireNotNull(formats.encode(true)), false) }
        assertThrows(IllegalArgumentException::class.java) { formats.select(requireNotNull(formats.encode(false)).replace("0000040000", "0000020000"), false) }
    }
    @Test fun codecProfileAndMultipleSelectedModesMustMatchAdvertisement() {
        val formats = ExtendedVideoFormats(listOf(uhd))
        val selected = requireNotNull(formats.encode(true))
        for (bad in listOf(selected.replace("02 01", "02 02"), selected.replace("000000200000", "000000280000"), selected.replace("0010", "0008")))
            assertThrows(IllegalArgumentException::class.java) { formats.select(bad, true) }
    }
}
