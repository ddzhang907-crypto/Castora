package com.echo.xcast.sender.discovery

import java.net.Inet4Address
import java.net.InetAddress

/** Only Wi-Fi/AP interfaces can supplement framework LANs; never infer LAN from a private IP alone. */
internal object HotspotInterfacePolicy {
    private val names = Regex("(?:wlan|swlan|ap)\\d+|(?:softap|br_softap)\\d*")
    fun eligible(name: String) = names.matches(name)
    fun usable(address: InetAddress, prefix: Int) = address is Inet4Address &&
        address.isSiteLocalAddress && !address.isLoopbackAddress && prefix in 1..30
}
