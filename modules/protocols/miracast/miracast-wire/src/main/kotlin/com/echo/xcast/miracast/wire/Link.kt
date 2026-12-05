package com.echo.xcast.miracast.wire

import java.net.InetAddress

/** Address resolution and ownership stay outside the IP session. Roles do not follow GO/GC. */
data class ResolvedLink(val local: InetAddress, val peer: InetAddress, val rtspPort: Int = 7236, val mtu: Int = 1500) {
    init { require(rtspPort in 1..65535 && mtu in 228..65535); require(!local.isAnyLocalAddress && !peer.isAnyLocalAddress) }
}
