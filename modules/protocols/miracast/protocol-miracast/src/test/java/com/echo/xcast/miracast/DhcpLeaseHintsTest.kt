package com.echo.xcast.miracast

import com.echo.xcast.miracast.platform.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DhcpLeaseHintsTest {
    private val peer = P2pPeer("a0:11:22:33:44:55", "b0:66:77:88:99:aa", "phone", 7236)
    private val group = P2pGroup("p2p0", NeighborTable.ipv4("192.168.49.1")!!, listOf(peer), 1, 24)
    private fun lease(ip: String = "192.168.49.2", mac: String = peer.interfaceAddress!!, expiry: Long = 200) =
        "$expiry $mac $ip phone *"
    private fun hints(text: String, topology: P2pGroup = group) = DhcpLeaseHints.matching(text, topology, peer, 100)

    @Test fun exactCurrentPeerAndSameSubnetAreRequiredEvenWithTwoPhones() {
        val other = peer.copy(address = "c0:11:22:33:44:55", interfaceAddress = null)
        val text = lease() + "\n" + lease("192.168.49.3", other.address) + "\n" +
            lease("192.168.49.4", "b0:66:77:88:99:ab") + "\n" + lease("192.168.88.2")
        assertEquals(listOf("192.168.49.2"), hints(text, group.copy(peers = listOf(peer, other))).map { it.ip.hostAddress })
        assertTrue(hints(lease(), group.copy(prefixLength = null)).isEmpty())
        assertTrue(hints(lease(), group.copy(peers = emptyList())).isEmpty())
        assertTrue(hints(lease(), group.copy(peers = listOf(peer, other.copy(interfaceAddress = peer.interfaceAddress)))).isEmpty())
    }

    @Test fun expiredConflictingAndMalformedLeasesCannotTriggerProbes() {
        for (ip in listOf("192.168.49.1", "192.168.49.0", "192.168.49.255", "127.0.0.1", "224.0.0.1", "host", "169.254.1.2"))
            assertTrue(ip, hints(lease(ip)).isEmpty())
        for (expiry in listOf(-1L, 99L, 100L)) assertTrue(hints(lease(expiry = expiry)).isEmpty())
        for (mac in listOf("bad", "00:00:00:00:00:00", "ff:ff:ff:ff:ff:ff")) assertTrue(hints(lease(mac = mac)).isEmpty())
        assertTrue(hints(lease() + "\n" + lease(mac = "c0:11:22:33:44:55")).isEmpty())
        assertEquals(1, hints(lease(expiry = 0)).size)
        assertEquals(1, hints(lease() + "\n" + lease()).size)
        assertEquals(4, hints((2..20).joinToString("\n") { lease("192.168.49.$it") }).size)
    }

    @Test fun fileReaderBoundsInputAndReportsUnavailableWithoutShellFallback() = runBlocking<Unit> {
        val file = File.createTempFile("xcast-dhcp", ".leases")
        try {
            file.writeText(lease())
            assertEquals(lease(), DnsmasqLeaseReader(file).read())
            file.writeBytes(ByteArray(64 * 1024 + 1))
            assertTrue(runCatching { DnsmasqLeaseReader(file).read() }.exceptionOrNull() is IOException)
            assertTrue(runCatching { DnsmasqLeaseReader(File(file, "missing")).read() }.exceptionOrNull() is IOException)
        } finally { file.delete() }
    }
}
