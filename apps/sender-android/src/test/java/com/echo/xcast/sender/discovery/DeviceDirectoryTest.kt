package com.echo.xcast.sender.discovery

import com.echo.xcast.wire.DiscoveryPacket.Announcement
import com.echo.xcast.wire.DiscoveryProtocol.EXPIRY_MS
import org.junit.Assert.*
import org.junit.Test

class DeviceDirectoryTest {
    private val tv = Announcement("a", "TV", "first", 1, 8000)
    private val address = "192.168.1.108"

    @Test fun sameNamesStaySeparateAndRepeatedAnnouncementsDeduplicateById() {
        val list = DeviceDirectory()
        list.update(tv, address, 0)
        list.update(tv.copy(sequence = 2), address, 1)
        list.update(tv.copy(deviceId = "b"), "192.168.1.109", 1)
        assertEquals(listOf("a", "b"), list.devices.map { it.id })
        list.update(tv.copy(sequence = 3, name = "客厅", port = 9000), address, 2)
        assertEquals(ReceiverDevice("a", "客厅", address, 9000), list.devices.first { it.id == "a" })
    }

    @Test fun duplicateOrOutOfOrderPacketsDoNotExtendExpiry() {
        val list = DeviceDirectory()
        list.update(tv.copy(sequence = 2), address, 0)
        list.update(tv.copy(sequence = 2), address, EXPIRY_MS - 1)
        list.update(tv, address, EXPIRY_MS - 1)
        list.expire(EXPIRY_MS)
        assertTrue(list.devices.isEmpty())
        list.update(tv.copy(sequence = 3), address, EXPIRY_MS + 1)
        assertEquals(1, list.devices.size)
    }

    @Test fun freshAnnouncementsExtendLeaseAndMissingGoodbyeExpires() {
        val list = DeviceDirectory()
        list.update(tv, address, 0)
        list.update(tv.copy(sequence = 2), address, 3000)
        list.expire(EXPIRY_MS)
        assertEquals(1, list.devices.size)
        list.expire(EXPIRY_MS + 3000)
        assertTrue(list.devices.isEmpty())
    }

    @Test fun goodbyeRemovesImmediatelyAndDelayedAnnouncementCannotResurrect() {
        val list = DeviceDirectory()
        list.update(tv, address, 0)
        list.update(tv.copy(sequence = 3, alive = false), address, 1)
        list.update(tv.copy(sequence = 2), address, 2)
        assertTrue(list.devices.isEmpty())
        list.update(tv.copy(instance = "second"), address, 3)
        assertEquals(1, list.devices.size)
    }

    @Test fun oldGenerationCannotOverwriteOrRemoveRestartedReceiver() {
        val list = DeviceDirectory()
        list.update(tv, address, 0)
        val next = tv.copy(instance = "second", port = 9000)
        list.update(next, address, 1)
        list.update(tv.copy(sequence = 99), address, 2)
        list.update(tv.copy(sequence = 100, alive = false), address, 3)
        list.update(next.copy(sequence = 2, alive = false), "192.168.1.109", 4)
        assertEquals(listOf(ReceiverDevice("a", "TV", address, 9000)), list.devices)
    }

    @Test fun goodbyeArrivingBeforeAnnouncementStillPreventsResurrection() {
        val list = DeviceDirectory()
        list.update(tv.copy(sequence = 2, alive = false), address, 0)
        list.update(tv, address, 1)
        assertTrue(list.devices.isEmpty())
    }

    @Test fun boundsDirectoryAndValidatesManualAddressWithoutDns() {
        val list = DeviceDirectory()
        repeat(65) { list.update(tv.copy(deviceId = "$it"), address, 0) }
        assertEquals(64, list.devices.size)
        assertEquals(ManualEndpoint("192.168.1.1", 65535), ManualEndpoint.parse("192.168.1.1:65535"))
        for (invalid in listOf("host:42", "127.0.0.1:42", "224.0.0.1:42", "1.2.3.256:42",
            "1.2.3.4:0", "1.2.3.4:65536", "[::1]:42", "169.254.1.1:42"))
            assertThrows(IllegalArgumentException::class.java) { ManualEndpoint.parse(invalid) }
    }
}
