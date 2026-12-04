package app.castora.media

import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import org.junit.Assert.*
import org.junit.Test

class MediaNetworkTest {
    private val policy = MediaNetwork(InetAddress.getByName("192.168.2.24") as Inet4Address, 24)
    @Test fun localMediaAndPublicHttpsAreAllowed() {
        assertTrue(policy.valid("http://192.168.2.8:8090/a.mp4"))
        assertTrue(policy.valid("https://example.org/a"))
        assertTrue(policy.allowed(InetAddress.getByName("8.8.8.8")))
    }
    @Test fun ownDeviceOtherPrivateNetworksAndSpecialTargetsAreExcluded() {
        for (ip in listOf("127.0.0.1","192.168.2.24","192.168.2.255","192.168.2.0","10.0.1.1","100.64.1.1","169.254.10.1","224.0.0.1","::1"))
            assertFalse(ip,policy.allowed(InetAddress.getByName(ip)))
        for (url in listOf("file:///a","http://user:password@example.org/a","http://127.0.0.1/a","http://192.168.2.8:22/a"))
            assertFalse(url,policy.valid(url))
    }

    @Test fun hotspotWithoutANetworkHandleFiltersSystemDnsResults() {
        val dns = policy.client(null).dns
        assertEquals(listOf(InetAddress.getByName("192.168.2.8")), dns.lookup("192.168.2.8"))
        for (host in listOf("127.0.0.1", "192.168.2.24", "192.168.3.8")) {
            assertThrows(UnknownHostException::class.java) { dns.lookup(host) }
        }
    }
}
