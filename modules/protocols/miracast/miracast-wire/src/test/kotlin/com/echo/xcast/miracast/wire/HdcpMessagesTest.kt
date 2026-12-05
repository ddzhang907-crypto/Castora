package com.echo.xcast.miracast.wire

import org.junit.Assert.*
import org.junit.Test

class HdcpMessagesTest {
    @Test fun arbitraryFragmentationAndCoalescingKeepMessageBoundaries() {
        val expected = listOf(HdcpMessages.message(2, ByteArray(8)), HdcpMessages.info(19),
            HdcpMessages.message(3, ByteArray(523)), HdcpMessages.message(11, ByteArray(24)))
        val all = expected.fold(byteArrayOf()) { a, b -> a + b }
        for (size in listOf(1, 2, 7, 64, all.size)) {
            val decoder = HdcpMessageDecoder(); val actual = mutableListOf<ByteArray>()
            all.toList().chunked(size).forEach { decoder.feed(it.toByteArray(), actual::add) }; decoder.finish()
            assertEquals(expected.size, actual.size)
            expected.zip(actual).forEach { (a, b) -> assertArrayEquals(a, b) }
        }
    }
    @Test fun declaredExtensionsAreConsumedAndMalformedFramesFail() {
        val decoder = HdcpMessageDecoder(); val messages = mutableListOf<ByteArray>()
        decoder.feed(byteArrayOf(18, 0, 6, 1, 7, 8) + HdcpMessages.info(20), messages::add)
        assertEquals(2, messages.size)
        assertTrue(runCatching { HdcpMessageDecoder().feed(byteArrayOf(18, 0, 3)) {} }.isFailure)
        assertTrue(runCatching { HdcpMessageDecoder().feed(byteArrayOf(19, 127, 127)) {} }.isFailure)
        assertTrue(runCatching { HdcpMessageDecoder().feed(byteArrayOf(127)) {} }.isFailure)
        val partial = HdcpMessageDecoder(); partial.feed(byteArrayOf(2, 0)) {}
        assertTrue(runCatching { partial.finish() }.isFailure)
    }
}
