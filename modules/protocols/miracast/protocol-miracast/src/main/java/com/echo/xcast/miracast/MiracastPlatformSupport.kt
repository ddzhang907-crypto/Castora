package com.echo.xcast.miracast

import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pManager

/** Read-only preflight. Never creates a channel, removes a group or changes Wi-Fi. */
object MiracastPlatformSupport {
    fun unsupportedReason(context: Context): String? {
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT))
            return "Wi-Fi Direct hardware is unavailable"
        if (context.checkSelfPermission("android.permission.CONFIGURE_WIFI_DISPLAY") != PackageManager.PERMISSION_GRANTED)
            return "System integration requires android.permission.CONFIGURE_WIFI_DISPLAY"
        val namePermissions = listOf("NETWORK_SETTINGS", "NETWORK_STACK", "OVERRIDE_WIFI_CONFIG")
        if (namePermissions.none { context.checkSelfPermission("android.permission.$it") == PackageManager.PERMISSION_GRANTED })
            return "System integration requires NETWORK_SETTINGS, NETWORK_STACK or OVERRIDE_WIFI_CONFIG"
        return runCatching {
            val manager = requireNotNull(context.getSystemService(WifiP2pManager::class.java))
            val type = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
            type.getConstructor()
            require(type.methods.any { it.name in setOf("setEnabled", "setWfdEnabled") && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) })
            listOf("setDeviceType", "setControlPort", "setMaxThroughput").forEach { type.getMethod(it, Int::class.javaPrimitiveType) }
            type.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType)
            wfdSetter(manager, type)
            manager.javaClass.getMethod("setDeviceName", WifiP2pManager.Channel::class.java, String::class.java,
                WifiP2pManager.ActionListener::class.java)
            null
        }.getOrElse { "Required Wi-Fi Display interface is unavailable: ${it.javaClass.simpleName}" }
    }

    internal fun wfdSetter(manager: WifiP2pManager, type: Class<*>) =
        manager.javaClass.methods.first { it.name in setOf("setWfdInfo", "setWFDInfo") &&
            it.parameterTypes.contentEquals(arrayOf(WifiP2pManager.Channel::class.java, type, WifiP2pManager.ActionListener::class.java)) }
}
