package com.echo.xcast.common.android

import java.net.InetAddress
import org.junit.Assert.*
import org.junit.Test

class DiscoveryInterfacesTest {
    private val wifi = LanInterface("wlan0", 10, true, listOf("192.168.1.2"))
    private val ethernet = LanInterface("eth0", 20, false, listOf("10.0.0.2"))
    private val hotspot = LanInterface("ap0", null, true, listOf("192.168.43.1"))
    private val p2p = LanInterface("p2p-wlan0-0", null, true, listOf("192.168.49.1"))

    @Test fun discoversAllConnectedLanInterfacesWithoutInventingNetworkHandles() {
        val result = DiscoveryInterfaces.merge(listOf(wifi, ethernet),
            listOf(wifi.copy(networkId = null), ethernet.copy(networkId = null), hotspot, p2p))
        assertEquals(setOf(wifi, ethernet, hotspot, p2p), result.toSet())
        assertNull(result.first { it.interfaceName == p2p.interfaceName }.networkId)
        for (name in listOf("wlan0", "eth0", "enp2s0", "swlan0", "softap0", "br_softap", "p2p0", "p2p-wlan0-0"))
            assertTrue(name, DiscoveryInterfaces.eligible(name))
        for (name in listOf("lo", "rmnet_data0", "ccmni0", "tun0", "ppp0", "awdl0"))
            assertFalse(name, DiscoveryInterfaces.eligible(name))
    }

    @Test fun osRemovalAndDhcpChangesReplaceStaleFrameworkAddresses() {
        val changed = wifi.copy(networkId = null, addresses = listOf("192.168.2.2"))
        assertEquals(listOf(changed.copy(networkId = 10)), DiscoveryInterfaces.merge(listOf(wifi, ethernet), listOf(changed)))
        assertTrue(DiscoveryInterfaces.merge(listOf(wifi), emptyList()).isEmpty())
    }

    @Test fun addingSecondaryInterfacePreservesPrimaryButHotspotAndP2pCanStartAlone() {
        val previous = DiscoveryInterfaces.primary(listOf(wifi), null)
        assertEquals(previous, DiscoveryInterfaces.primary(listOf(ethernet, hotspot, p2p, wifi), previous))
        assertEquals(p2p.interfaceName, DiscoveryInterfaces.primary(listOf(p2p), previous)?.interfaceName)
        assertNull(DiscoveryInterfaces.primary(emptyList(), previous))
        assertEquals(hotspot.interfaceName, DiscoveryInterfaces.primary(listOf(hotspot), null)?.interfaceName)
    }

    @Test fun discoveryDoesNotRequireInternetOrPrivateAddressing() {
        for (ip in listOf("169.254.2.3", "192.168.49.1", "10.0.0.1", "fe80::1"))
            assertTrue(DiscoveryInterfaces.usable(InetAddress.getByName(ip)))
        for (ip in listOf("0.0.0.0", "127.0.0.1", "224.0.0.251", "::", "::1", "ff02::fb"))
            assertFalse(DiscoveryInterfaces.usable(InetAddress.getByName(ip)))
    }

    @Test fun hotspotAloneProvidesDiscoveryAndDlnaEndpointWithoutAnyManagedNetwork() {
        for (name in listOf("ap0", "wlan0", "swlan0", "softap0", "br_softap")) {
            val local = hotspot.copy(interfaceName = name, interfaceIndex = 7)
            val snapshot = LanSnapshot(discoveryInterfaces = DiscoveryInterfaces.merge(emptyList(), listOf(local)))
            assertNull(snapshot.primary)
            assertTrue(snapshot.interfaces.isEmpty())
            assertEquals(listOf(local), snapshot.discoveryInterfaces)
            val endpoint = requireNotNull(DiscoveryInterfaces.primary(snapshot.discoveryInterfaces, null))
            assertEquals(name, endpoint.interfaceName)
            assertEquals("192.168.43.1", endpoint.ipv4)
            assertNull(endpoint.networkId)
        }
    }
}
