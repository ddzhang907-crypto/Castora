package com.echo.xcast.sender.discovery

import com.echo.xcast.wire.DiscoveryPacket.Announcement
import com.echo.xcast.wire.DiscoveryProtocol

data class ReceiverDevice(val id: String, val name: String, val address: String, val port: Int)

/** Worker-confined, bounded soft-state directory; the installed device ID is its identity. */
class DeviceDirectory {
    private data class Entry(val device: ReceiverDevice, val instance: String, val sequence: Long, val expires: Long)
    private val entries = linkedMapOf<String, Entry>()
    private val retired = linkedMapOf<Pair<String, String>, Long>()
    val devices: List<ReceiverDevice> get() = entries.values.map { it.device }.sortedWith(compareBy({ it.name }, { it.id }))

    fun update(message: Announcement, address: String, now: Long) {
        expire(now)
        val key = message.deviceId to message.instance
        if (key in retired) return
        val old = entries[message.deviceId]
        if (old?.instance == message.instance && message.sequence <= old.sequence) return
        if (!message.alive) {
            if (old != null && (old.instance != message.instance || old.device.address != address)) return
            entries.remove(message.deviceId)
            retire(key, now)
            return
        }
        if (old == null && entries.size >= 64) return
        if (old != null && old.instance != message.instance) retire(message.deviceId to old.instance, now)
        entries[message.deviceId] = Entry(ReceiverDevice(message.deviceId, message.name, address, message.port),
            message.instance, message.sequence, now + DiscoveryProtocol.EXPIRY_MS)
    }

    fun expire(now: Long) {
        entries.entries.removeAll { it.value.expires <= now }
        retired.entries.removeAll { it.value <= now }
    }

    private fun retire(key: Pair<String, String>, now: Long) {
        retired[key] = now + DiscoveryProtocol.EXPIRY_MS
        if (retired.size > 128) retired.remove(retired.keys.first())
    }
}

data class ManualEndpoint(val address: String, val port: Int) {
    companion object {
        fun parse(value: String): ManualEndpoint {
            val parts = value.trim().replace('。', '.').replace('．', '.').replace('：', ':').split(':')
            require(parts.size == 2)
            val octets = parts[0].split('.')
            require(octets.size == 4 && octets.all { it.isNotEmpty() && it.length <= 3 && it.all(Char::isDigit) })
            val bytes = octets.map { it.toInt().also { n -> require(n in 0..255) } }
            require(bytes[0] in 1..223 && bytes[0] != 127 && !(bytes[0] == 169 && bytes[1] == 254))
            val port = parts[1].toInt().also { require(it in 1..65535) }
            return ManualEndpoint(bytes.joinToString("."), port)
        }
    }
}
