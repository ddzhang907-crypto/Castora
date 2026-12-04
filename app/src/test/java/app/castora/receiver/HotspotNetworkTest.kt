package app.castora.receiver

import app.castora.dlna.Lan
import java.net.Inet4Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HotspotNetworkTest {
    private fun endpoint(name: String, address: String, prefix: Int = 24) =
        InterfaceAddress(name, InetAddress.getByName(address) as Inet4Address, prefix)

    @Test fun hotspotWithMobileUpstreamUsesTheDownstreamAddressAndActualPrefix() {
        val routes = listOf(
            endpoint("rmnet_data2", "10.0.0.1", 30),
            endpoint("wlan0", "172.16.2.8"),
            endpoint("wlan1", "192.168.33.84", 26),
        )
        assertEquals(
            ReceiverNetwork(NetworkLink.Hotspot, Lan("192.168.33.84", 26, true)),
            selectHotspot(routes, setOf("rmnet_data2", "wlan0"), null),
        )
    }

    @Test fun tetheringReportAllowsVendorNamesAndAnEmptyReportClearsTheHotspot() {
        val routes = listOf(endpoint("vendor_wifi_ap", "10.42.3.17"), endpoint("wlan1", "192.168.9.13"))
        assertEquals("10.42.3.17", selectHotspot(routes, emptySet(), setOf("vendor_wifi_ap"))?.lan?.address)
        assertNull(selectHotspot(routes, emptySet(), emptySet()))
    }

    @Test fun managedWifiTunnelsPointToPointLinksAndNonLanAddressesCannotBecomeHotspots() {
        val routes = listOf(
            endpoint("wlan0", "192.168.1.7"), endpoint("tun0", "10.7.0.1"),
            endpoint("p2p0", "192.168.49.1"), endpoint("rmnet_data1", "10.0.0.4"),
            endpoint("ap0", "192.168.22.6", 32), endpoint("softap0", "169.254.4.5"),
            endpoint("wlan2", "203.0.113.1"),
        )
        assertNull(selectHotspot(routes, setOf("wlan0"), null))
    }
}
