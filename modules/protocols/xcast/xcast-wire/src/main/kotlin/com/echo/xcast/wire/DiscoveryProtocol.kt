package com.echo.xcast.wire

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

sealed interface DiscoveryPacket {
    data object Query : DiscoveryPacket
    data class Announcement(val deviceId: String, val name: String, val instance: String,
        val sequence: Long, val port: Int, val alive: Boolean = true) : DiscoveryPacket
}

/** Small IPv4 LAN discovery protocol. Addresses always come from the UDP source, never the payload. */
object DiscoveryProtocol {
    const val GROUP = "239.255.88.88"
    const val PORT = 45888
    const val MAX_BYTES = 1200
    const val ANNOUNCE_MS = 3_000L
    const val QUERY_MS = 2_000L
    const val EXPIRY_MS = 12_000L
    private const val MAGIC = 0x58434401 // X C D, wire version 1

    fun encode(packet: DiscoveryPacket): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            when (packet) {
                DiscoveryPacket.Query -> output.writeByte(1)
                is DiscoveryPacket.Announcement -> {
                    require(packet.sequence >= 0 && packet.port in 1..65535)
                    output.writeByte(if (packet.alive) 2 else 3)
                    output.writeLong(packet.sequence)
                    output.writeShort(packet.port)
                    fun text(value: String, limit: Int) {
                        val encoded = value.toByteArray(Charsets.UTF_8)
                        require(value.isNotBlank() && encoded.size in 1..limit)
                        output.writeShort(encoded.size)
                        output.write(encoded)
                    }
                    text(packet.deviceId, 128)
                    text(packet.name, 512)
                    text(packet.instance, 64)
                }
            }
        }
        return bytes.toByteArray().also { require(it.size <= MAX_BYTES) }
    }

    /** Malformed, unknown-version or unrelated datagrams are ignored without changing discovery state. */
    fun decode(bytes: ByteArray): DiscoveryPacket? {
        if (bytes.size !in 5..MAX_BYTES) return null
        return try {
            val input = DataInputStream(ByteArrayInputStream(bytes))
            require(input.readInt() == MAGIC)
            val packet = when (val kind = input.readUnsignedByte()) {
                1 -> DiscoveryPacket.Query
                2, 3 -> {
                    val sequence = input.readLong().also { require(it >= 0) }
                    val port = input.readUnsignedShort().also { require(it != 0) }
                    fun text(limit: Int): String {
                        val size = input.readUnsignedShort().also { require(it in 1..minOf(limit, input.available())) }
                        val value = ByteArray(size).also(input::readFully)
                        return WireCodec.utf8(value).also { require(it.isNotBlank()) }
                    }
                    DiscoveryPacket.Announcement(text(128), text(512), text(64), sequence, port, kind == 2)
                }
                else -> return null
            }
            require(input.available() == 0)
            packet
        } catch (_: IOException) { null }
        catch (_: IllegalArgumentException) { null }
    }

    fun sameSubnet(local: ByteArray, prefix: Int, remote: ByteArray): Boolean =
        local.size == 4 && remote.size == 4 && prefix in 1..32 && (0 until prefix).all { bit ->
            val mask = 1 shl (7 - bit % 8)
            (local[bit / 8].toInt() and mask) == (remote[bit / 8].toInt() and mask)
        }
}
