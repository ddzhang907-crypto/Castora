package com.echo.xcast.wire

import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.net.SocketTimeoutException
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class WireCodecTest {
    @Test fun timeoutInHeaderOrBodyPreservesPartialFrameAndNextFrameBoundary() {
        val first = XCastMessages.hello(1, "phone", "中文手机")
        val second = ControlMessage("PING", 2, "session")
        val data = WireCodec.encode(first) + WireCodec.encode(second)
        for (cut in listOf(0, 2, 10)) {
            var now = 0L
            var interrupted = false
            val timeout = ControlIdleTimeout(now)
            val input = object : ByteArrayInputStream(data) {
                override fun read(): Int {
                    if (pos == cut && !interrupted) {
                        interrupted = true; now = 30_000; throw SocketTimeoutException()
                    }
                    return super.read()
                }
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                    val next = read()
                    if (next < 0) return -1
                    bytes[offset] = next.toByte(); return 1
                }
            }
            assertEquals(first, WireCodec.read(input, onReadTimeout = { timeout.remainingMs(now) }) { timeout.remainingMs(now) })
            assertEquals(ControlIdleTimeout.State.SUSPECT, timeout.state)
            timeout.received(now)
            assertEquals(second, WireCodec.read(input))
            assertNull(WireCodec.read(input))
        }
    }

    @Test fun secondReadTimeoutPropagatesWithoutRestartingFrame() {
        var now = 0L
        val timeout = ControlIdleTimeout(now)
        val input = object : ByteArrayInputStream(byteArrayOf(0)) {
            override fun read(): Int { now += 30_000; throw SocketTimeoutException() }
        }
        assertThrows(SocketTimeoutException::class.java) {
            WireCodec.read(input, onReadTimeout = { timeout.remainingMs(now) }) { timeout.remainingMs(now) }
        }
        assertEquals(60_000L, now)
    }

    @Test fun fixedWireVectorUsesNetworkByteOrderAndNoLineDelimiter() {
        val payload = """{"v":1,"type":"PING","id":2,"sessionId":"s","body":{}}"""
        val golden = byteArrayOf(0, 0, 0, 54) + payload.toByteArray()
        assertEquals(54, payload.length)
        assertEquals(ControlMessage("PING", 2, "s"), WireCodec.read(ByteArrayInputStream(golden)))
        assertArrayEquals(golden, WireCodec.encode(ControlMessage("PING", 2, "s")))
    }
    @Test fun fragmentedUtf8AndCoalescedFramesKeepBoundaries() {
        val first = XCastMessages.hello(1, "phone", "中文手机")
        val second = ControlMessage("PING", 2, "session")
        val data = WireCodec.encode(first) + WireCodec.encode(second)
        val input = object : ByteArrayInputStream(data) {
            override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(1, length))
        }
        assertEquals(first, WireCodec.read(input))
        assertEquals(second, WireCodec.read(input))
        assertNull(WireCodec.read(input))
    }

    @Test fun invalidLengthsAndTruncatedFramesFailBeforeParsing() {
        for (length in listOf(0, -1, 65_537, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) {
                WireCodec.read(ByteArrayInputStream(ByteBuffer.allocate(4).putInt(length).array()))
            }
        }
        val frame = WireCodec.encode(XCastMessages.hello(1, "p", "phone"))
        for (length in listOf(1, 3, 4, frame.size - 1)) assertThrows(EOFException::class.java) {
            WireCodec.read(ByteArrayInputStream(frame.copyOf(length)))
        }
    }

    @Test fun rejectsInvalidUtf8AndDeepJson() {
        assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            WireCodec.decodePayload(byteArrayOf(0xc3.toByte(), 0x28))
        }
        assertThrows(IllegalArgumentException::class.java) {
            WireCodec.decodePayload(("[".repeat(17) + "]".repeat(17)).toByteArray())
        }
        for (field in listOf("\"v\":\"1\"", "\"v\":0", "\"v\":1.1")) assertThrows(IllegalArgumentException::class.java) {
            WireCodec.decodePayload("{$field,\"type\":\"HELLO\",\"id\":1,\"body\":{}}".toByteArray())
        }
    }

}
