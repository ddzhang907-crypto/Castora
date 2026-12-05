package com.echo.xcast.media.ts

import org.junit.Assert.*
import org.junit.Test

class BitsTest {
    @Test fun hevcHeaderSkipsEscapesAcrossUnalignedReads() {
        val bits = Bits(byteArrayOf(0x26, 1, 0, 0, 3, 1, 0xab.toByte(), 0xcd.toByte()), 2)
        assertEquals(0, bits.read(13))
        assertEquals(1, bits.read(11))
        assertEquals(0xa, bits.read(4))
        assertEquals(0xbcd, bits.read(12))
        assertThrows(IllegalArgumentException::class.java) { bits.bit() }
    }

    @Test fun escapedThreeIsDataAndHeaderBytesAreNotEscapeContext() {
        val bits = Bits(byteArrayOf(0, 0, 3, 0, 0, 3, 3), 2)
        assertEquals(3, bits.read(8))
        assertEquals(3, bits.read(24))
        assertEquals(0, bits.read(0))
        assertThrows(IllegalArgumentException::class.java) { bits.read(1) }
        assertThrows(IllegalArgumentException::class.java) { Bits(byteArrayOf(0, 0, 0, 3)).read(17) }
    }

    @Test fun readsUnsigned32BitsAndExpGolombWithoutScanningSlicePayload() {
        assertEquals(-1, Bits(byteArrayOf(0x65, -1, -1, -1, -1)).read(32))
        val payload = ByteArray(4 * 1024 * 1024)
        // ue(0), ue(1), ue(2), ue(3), ue(4): 1 010 011 00100 00101.
        payload[0] = 0x65; payload[1] = 0xa6.toByte(); payload[2] = 0x42; payload[3] = 0x80.toByte()
        val bits = Bits(payload)
        assertEquals(listOf(0, 1, 2, 3, 4), List(5) { bits.ue() })
    }
}
