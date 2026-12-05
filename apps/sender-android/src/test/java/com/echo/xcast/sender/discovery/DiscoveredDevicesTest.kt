package com.echo.xcast.sender.discovery

import com.echo.xcast.sender.api.SenderDevice
import org.junit.Assert.*
import org.junit.Test

class DiscoveredDevicesTest {
    private val selected = SenderDevice("tv", "Old name", "192.0.2.1", "description", 1234)

    @Test fun discoveryUpdatesNamesAndMergesProtocolsWithoutAutoConnecting() {
        val result = mergeDiscoveredDevices(listOf(selected),
            listOf(ReceiverDevice("uuid:TV", "New name", "192.0.2.1", 1234)), null, null, false)
        assertEquals(listOf(selected.copy(name = "New name")), result.devices)
        assertNull(result.selected)
        assertNull(result.connectedId)
    }

    @Test fun offlineDeviceAndItsConnectionMarkDisappearFromLiveResults() {
        val result = mergeDiscoveredDevices(emptyList(), emptyList(), selected, "tv", false)
        assertTrue(result.devices.isEmpty())
        assertNull(result.selected)
        assertNull(result.connectedId)
    }

    @Test fun scanningAndCastingKeepTheEstablishedSelection() {
        val result = mergeDiscoveredDevices(emptyList(), emptyList(), selected, "tv", true)
        assertEquals(listOf(selected), result.devices)
        assertEquals(selected, result.selected)
        assertEquals("tv", result.connectedId)
    }

    @Test fun changedEndpointRequiresFreshVerification() {
        val result = mergeDiscoveredDevices(emptyList(),
            listOf(ReceiverDevice("tv", "New name", "192.0.2.2", 2345)), selected, "tv", false)
        assertEquals("192.0.2.2", result.selected?.address)
        assertEquals(2345, result.selected?.mirrorPort)
        assertNull(result.connectedId)
    }

    @Test fun partialDiscoveryAfterSettingsKeepsActiveMirrorConnection() {
        val dlnaOnly = selected.copy(name = "New name", mirrorPort = null)
        val result = mergeDiscoveredDevices(listOf(dlnaOnly), emptyList(), selected, "tv", true)
        assertEquals(selected.copy(name = "New name"), result.selected)
        assertEquals("tv", result.connectedId)
        val restored = mergeDiscoveredDevices(listOf(dlnaOnly),
            listOf(ReceiverDevice("tv", "New name", selected.address, 1234)), result.selected, result.connectedId, true)
        assertEquals("tv", restored.connectedId)
    }

    @Test fun partialDiscoveryDoesNotPreserveOldPortAtANewAddress() {
        val result = mergeDiscoveredDevices(listOf(selected.copy(address = "192.0.2.2", mirrorPort = null)),
            emptyList(), selected, "tv", true)
        assertNull(result.selected?.mirrorPort)
        assertNull(result.connectedId)
    }

    @Test fun completedIdleDiscoveryCanRemoveMirrorCapability() {
        val result = mergeDiscoveredDevices(listOf(selected.copy(mirrorPort = null)), emptyList(), selected, "tv", false)
        assertNull(result.selected?.mirrorPort)
        assertNull(result.connectedId)
    }

    @Test fun disconnectedRefreshStartsEmptyAndLateDiscoveryDoesNotSelectADevice() {
        val cleared = mergeDiscoveredDevices(emptyList(), emptyList(), null, null, false)
        assertTrue(cleared.devices.isEmpty())
        val discovered = mergeDiscoveredDevices(listOf(selected), emptyList(), cleared.selected, cleared.connectedId, false)
        assertEquals(listOf(selected), discovered.devices)
        assertNull(discovered.selected)
    }
}
