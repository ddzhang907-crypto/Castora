package com.echo.xcast.wire

import org.junit.Assert.*
import org.junit.Test

class DiscoveryProtocolTest {
    private val announcement = DiscoveryPacket.Announcement("id", "客厅电视", "generation", 123, 65535)

    @Test fun queryHasFixedVersionedWireFormat() {
        val query = byteArrayOf(0x58, 0x43, 0x44, 0x01, 0x01)
        assertArrayEquals(query, DiscoveryProtocol.encode(DiscoveryPacket.Query))
        assertEquals(DiscoveryPacket.Query, DiscoveryProtocol.decode(query))
    }

    @Test fun announcementAndGoodbyeRoundTripWithUnicodeAndUnsignedPort() {
        for (message in listOf(announcement, announcement.copy(alive = false))) {
            assertEquals(message, DiscoveryProtocol.decode(DiscoveryProtocol.encode(message)))
        }
        val golden = byteArrayOf(0x58, 0x43, 0x44, 1, 2, 0, 0, 0, 0, 0, 0, 0, 1,
            0x1f, 0x40, 0, 1, 0x61, 0, 1, 0x62, 0, 1, 0x63)
        assertEquals(DiscoveryPacket.Announcement("a", "b", "c", 1, 8000), DiscoveryProtocol.decode(golden))
    }

    @Test fun rejectsTruncationTrailingDataAndOversizeDatagrams() {
        val bytes = DiscoveryProtocol.encode(announcement)
        for (size in 0 until bytes.size) assertNull("truncated at $size", DiscoveryProtocol.decode(bytes.copyOf(size)))
        assertNull(DiscoveryProtocol.decode(bytes + byteArrayOf(0)))
        assertNull(DiscoveryProtocol.decode(ByteArray(DiscoveryProtocol.MAX_BYTES + 1)))
        assertNull(DiscoveryProtocol.decode(DiscoveryProtocol.encode(DiscoveryPacket.Query) + byteArrayOf(0)))
    }

    @Test fun rejectsUnknownVersionKindInvalidSequencePortLengthsAndUtf8() {
        val bytes = DiscoveryProtocol.encode(DiscoveryPacket.Announcement("a", "b", "c", 1, 8000))
        fun invalid(change: (ByteArray) -> Unit) {
            assertNull(DiscoveryProtocol.decode(bytes.copyOf().also(change)))
        }
        invalid { it[0] = 0 }
        invalid { it[3] = 2 }
        invalid { it[4] = 4 }
        invalid { it[5] = -128 }
        invalid { it[13] = 0; it[14] = 0 }
        invalid { it[15] = 127 }
        invalid { it[16] = 0 }
        invalid { it[17] = -1 }
        assertThrows(IllegalArgumentException::class.java) { DiscoveryProtocol.encode(announcement.copy(name = " ")) }
        assertThrows(IllegalArgumentException::class.java) { DiscoveryProtocol.encode(announcement.copy(name = "中".repeat(171))) }
    }

    @Test fun subnetChecksUseActualInterfacePrefix() {
        val local = byteArrayOf(192.toByte(), 168.toByte(), 1, 108)
        assertTrue(DiscoveryProtocol.sameSubnet(local, 24, byteArrayOf(192.toByte(), 168.toByte(), 1, 103)))
        assertFalse(DiscoveryProtocol.sameSubnet(local, 24, byteArrayOf(192.toByte(), 168.toByte(), 49, 1)))
        assertTrue(DiscoveryProtocol.sameSubnet(local, 23, byteArrayOf(192.toByte(), 168.toByte(), 0, 103)))
        assertFalse(DiscoveryProtocol.sameSubnet(local, 0, local))
        assertFalse(DiscoveryProtocol.sameSubnet(local, 24, ByteArray(16)))
    }
}
