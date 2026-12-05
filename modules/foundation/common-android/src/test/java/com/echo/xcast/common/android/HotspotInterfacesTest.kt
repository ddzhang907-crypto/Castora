package com.echo.xcast.common.android

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class HotspotInterfacesTest {
    private val hotspot = LanEndpoint("wlan1", "192.168.154.220", null, true)

    @Test fun hotspotFillsMissingNetworkWithoutPretendingToHaveAFrameworkHandle() {
        assertEquals(hotspot, HotspotInterfaces.select(null, null, listOf(hotspot)))
        assertNull(hotspot.networkId)
        val managed = LanEndpoint("wlan0", "192.168.1.2", 10, true)
        assertEquals(managed, HotspotInterfaces.select(managed, hotspot, listOf(hotspot)))
        assertEquals(managed, LanSnapshot(managed).socketPrimary)
    }

    @Test fun removalAndAddressChangesCannotRetainStaleHotspot() {
        val other = hotspot.copy(interfaceName = "ap0", ipv4 = "192.168.43.1")
        assertEquals(hotspot, HotspotInterfaces.select(null, hotspot, listOf(other, hotspot)))
        assertEquals(other, HotspotInterfaces.select(null, hotspot, listOf(other)))
        assertNull(HotspotInterfaces.select(null, hotspot, emptyList()))
        val changed = hotspot.copy(ipv4 = "192.168.155.1")
        assertEquals(changed, HotspotInterfaces.select(null, hotspot, listOf(changed)))
    }

    @Test fun onlyUpstreamIndependentWifiInterfacesAndPrivateIpv4Qualify() {
        for (name in listOf("wlan0", "wlan1", "ap0", "swlan0", "softap0", "br_softap0")) assertTrue(HotspotInterfaces.eligible(name))
        for (name in listOf("rmnet_data0", "tun0", "p2p0", "p2p-wlan0-0", "awdl0", "lo")) assertFalse(HotspotInterfaces.eligible(name))
        assertTrue(HotspotInterfaces.usable(InetAddress.getByName(hotspot.ipv4), 24))
        for (ip in listOf("127.0.0.1", "169.254.1.2", "224.0.0.251", "8.8.8.8", "fe80::1")) {
            assertFalse(HotspotInterfaces.usable(InetAddress.getByName(ip), 24))
        }
        assertFalse(HotspotInterfaces.usable(InetAddress.getByName(hotspot.ipv4), 0))
        assertFalse(HotspotInterfaces.usable(InetAddress.getByName(hotspot.ipv4), 32))
    }
}
