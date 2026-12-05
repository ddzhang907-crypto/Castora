package com.echo.xcast.sender.discovery

import java.net.*
import org.junit.Assert.*
import org.junit.Test

class LanConnectionTest {
    @Test fun privateCellularVpnAndP2pInterfacesAreNotHotspots() {
        listOf("wlan0", "wlan1", "ap0", "swlan0", "softap0", "br_softap0").forEach {
            assertTrue(it, HotspotInterfacePolicy.eligible(it))
        }
        listOf("rmnet_data2", "tun0", "p2p0", "p2p-wlan0-0", "lo", "awdl0", "eth0").forEach {
            assertFalse(it, HotspotInterfacePolicy.eligible(it))
        }
        assertTrue(HotspotInterfacePolicy.usable(InetAddress.getByName("192.168.154.220"), 24))
        for (address in listOf("127.0.0.1", "169.254.1.1", "0.0.0.0", "224.0.0.251", "8.8.8.8", "fe80::1")) {
            assertFalse(address, HotspotInterfacePolicy.usable(InetAddress.getByName(address), 24))
        }
        assertFalse(HotspotInterfacePolicy.usable(InetAddress.getByName("192.168.154.220"), 0))
    }

    @Test fun hotspotAddressUsesItsRealPrefixAndRejectsOtherNetworks() {
        val address = LanAddress(InetAddress.getByName("192.168.154.220"), 24)
        assertTrue(address.contains(InetAddress.getByName("192.168.154.155")))
        assertFalse(address.contains(InetAddress.getByName("192.168.153.155")))
        assertFalse(address.contains(InetAddress.getByName("::1")))
        val subnet = LanAddress(InetAddress.getByName("192.168.154.220"), 25)
        assertFalse(subnet.contains(InetAddress.getByName("192.168.154.127")))
    }

    @Test fun interfaceOnlyTcpAndUdpBindTheSelectedLocalAddress() {
        val local = InetAddress.getByName("127.0.0.1")
        val iface = NetworkInterface.getByInetAddress(local)
        val lan = LanConnection(null, iface.name, listOf(LanAddress(local, 8)))
        ServerSocket(0, 1, local).use { server ->
            Socket().use { client ->
                lan.bindSocket(client, local)
                client.connect(InetSocketAddress(local, server.localPort), 1000)
                server.accept().use { assertEquals(local, it.inetAddress) }
                assertEquals(local, client.localAddress)
            }
        }
        DatagramSocket(null).use { socket ->
            lan.bindSocket(socket, local)
            assertEquals(local, socket.localAddress)
        }
        Socket().use { socket ->
            assertThrows(IllegalArgumentException::class.java) { lan.bindSocket(socket, InetAddress.getByName("192.168.1.2")) }
            assertFalse(socket.isBound)
        }
    }
}
