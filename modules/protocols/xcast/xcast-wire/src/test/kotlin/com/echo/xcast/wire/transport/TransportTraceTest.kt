package com.echo.xcast.wire.transport

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Test

class TransportTraceTest {
    @Test fun capturePreservesDatagramAndExportsVerifiableBoundedRecords() {
        val trace = TransportTrace("test", 1)
        val packet = VideoRtp(65535, 0xfffffff0L, 0xabcdef12L, true, byteArrayOf(0x65, 1, 2, 3)).bytes()
        val original = packet.copyOf()
        trace.packet(1, packet, packet.size, 10, 20)
        trace.packet(1, packet, packet.size, 30, 40)
        assertArrayEquals(original, packet)
        val lines = mutableListOf<String>()
        var archive: ByteArray? = null
        trace.dump(archive = { name, bytes -> assertTrue(name.startsWith("transport-test-")); archive = bytes }) { lines += it }
        assertTrue(lines.first().contains("records=1 overflow=1"))
        assertEquals(lines.first().removePrefix("BEGIN"), lines.last().removePrefix("END"))
        val compressed = Base64.decode(lines.filter { it.startsWith("DATA ") }.joinToString("") { it.substringAfterLast(' ') })
        assertArrayEquals(compressed, archive)
        val digest = MessageDigest.getInstance("SHA-256").digest(compressed).joinToString("") { "%02x".format(it) }
        assertTrue(lines.last().endsWith("sha256=$digest"))
        DataInputStream(GZIPInputStream(ByteArrayInputStream(compressed))).use { input ->
            assertEquals(0x58435431, input.readInt()); assertEquals(1, input.readInt())
            assertEquals(1, input.readLong()); repeat(6) { input.readLong() }
            val record = LongArray(8) { input.readLong() }
            assertArrayEquals(longArrayOf(1, 10, 20, 0xabcdef12L,
                (65535L shl 32) or (224L shl 24) or packet.size.toLong(), 0xfffffff0L,
                CRC32().apply { update(packet) }.value, 0), record)
            assertEquals(-1, input.read())
        }
    }
}
