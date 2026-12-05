package com.echo.xcast.common.android

import org.junit.Assert.*
import org.junit.Test

class LanSelectionTest {
    private val wifi = LanInterface("wlan0", 10, true, listOf("192.168.1.2", "fe80::1%wlan0"))
    private val ethernet = LanInterface("eth0", 20, false, listOf("10.0.0.2"))
    @Test fun p2pOrVpnDefaultAndInterfaceReorderingDoNotRetireAnExistingLan() {
        val previous = LanSelection.primary(listOf(wifi, ethernet), null, 10)!!
        val p2p = LanInterface("p2p0", 30, true, listOf("192.168.49.1"))
        for (default in listOf(20L, 30L, 40L, null)) {
            assertEquals(previous, LanSelection.primary(listOf(ethernet, p2p, wifi), previous, default))
        }
        assertEquals(ethernet.networkId, LanSelection.primary(listOf(p2p, ethernet), previous, 30)!!.networkId)
        assertNull(LanSelection.primary(listOf(p2p), previous, 30))
    }
    @Test fun changedHandleAndRemovedIpv4CannotReuseStaleNetwork() {
        val previous = LanSelection.primary(listOf(wifi), null, 10)!!
        assertEquals(11L, LanSelection.primary(listOf(wifi.copy(networkId = 11)), previous, 10)!!.networkId)
        assertNull(LanSelection.primary(listOf(wifi.copy(addresses = listOf("fe80::1", "169.254.1.2"))), previous, 10))
        assertFalse(LanSelection.eligible("awdl0"))
    }
}
