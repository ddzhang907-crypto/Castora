package com.echo.xcast.wire

import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.AudioSampleQueue

import org.junit.Assert.*
import org.junit.Test

class AudioTransportTest {
    @Test fun rfc3640SingleAuGoldenBytes() {
        val expected = byteArrayOf(0x80.toByte(), 0xe1.toByte(), 0x12, 0x34, 1, 2, 3, 4, 5, 6, 7, 8,
            0, 16, 0, 24, 0x21, 0x10, 0x56)
        val packet = AudioRtp(0x1234, 0x01020304, 0x05060708, byteArrayOf(0x21, 0x10, 0x56))
        assertArrayEquals(expected, packet.bytes())
        val decoded = requireNotNull(AudioRtp.parse(expected))
        assertEquals(packet.sequence, decoded.sequence); assertArrayEquals(packet.payload, decoded.payload)
    }
    @Test fun rejectsTruncatedOversizeAndUnsupportedHeaders() {
        val good = AudioRtp(1, 1, 1, byteArrayOf(1, 2, 3)).bytes()
        for ((index, value) in listOf(0 to 0x90, 1 to 97, 13 to 32, 15 to 25, 15 to 32)) {
            assertNull(AudioRtp.parse(good.copyOf().also { it[index] = value.toByte() }))
        }
        assertNull(AudioRtp.parse(good, good.size - 1))
        assertEquals(1200, AudioRtp(1, 1, 1, ByteArray(1184)).bytes().size)
        assertTrue(runCatching { AudioRtp(1, 1, 1, ByteArray(1185)).bytes() }.isFailure)
    }
    @Test fun reordersWrapsAndSkipsMissingAuWithoutBlockingVideo() {
        val queue = AudioSampleQueue(7)
        fun put(seq: Int, now: Long, ssrc: Long = 7) = queue.offer(AudioRtp(seq, 0, ssrc, byteArrayOf(1)), now)
        put(65535, 0); val first = requireNotNull(queue.peek(0)); queue.remove(first)
        put(1, 100); put(1, 101); put(0, 102, 9)
        assertNull(queue.peek(19_000))
        put(0, 500); val wrapped = requireNotNull(queue.peek(500)); assertEquals(65536, wrapped.sequence)
        assertFalse(wrapped.discontinuity); queue.remove(wrapped)
        queue.remove(requireNotNull(queue.peek(500)))
        put(3, 600); assertNull(queue.peek(20_599))
        val gap = requireNotNull(queue.peek(20_600)); assertTrue(gap.discontinuity); queue.remove(gap)
        put(2, 21_000); assertEquals(0, queue.size)
    }
    @Test fun boundedAudioRetainsOriginalAge() {
        val queue = AudioSampleQueue(7)
        repeat(10) { queue.offer(AudioRtp(it, it * 1024L, 7, ByteArray(1000)), it.toLong()) }
        assertEquals(6, queue.size); assertEquals(4, queue.dropped)
        assertTrue(requireNotNull(queue.peek(25_000)).discontinuity)
        assertNull(queue.peek(100_010)); assertEquals(0, queue.size)
    }

    @Test fun tolerantAudioPreservesWifiBatchesWithoutDiscardingThePrefix() {
        val queue = AudioSampleQueue(7, AudioCodec.OPUS, tolerateBursts = true)
        repeat(16) { queue.offer(AudioRtp(it, it * 480L, 7, byteArrayOf(1), AudioCodec.OPUS), 1_000_000) }
        repeat(16) { index ->
            val sample = requireNotNull(queue.peek(1_080_000))
            assertEquals(index.toLong(), sample.sequence)
            assertFalse(sample.discontinuity)
            queue.remove(sample)
        }
        assertEquals(0, queue.dropped)
        assertEquals(0, queue.size)
    }

    @Test fun tolerantAudioStillBoundsMemoryAndOriginalArrivalAge() {
        val queue = AudioSampleQueue(7, AudioCodec.OPUS, tolerateBursts = true)
        repeat(60) { queue.offer(AudioRtp(it, it * 240L, 7, byteArrayOf(1), AudioCodec.OPUS), 1_000_000) }
        assertEquals(48, queue.size)
        assertEquals(12, queue.dropped)
        assertTrue(requireNotNull(queue.peek(1_030_000)).discontinuity)
        assertNull(queue.peek(1_300_001))
        assertEquals(60, queue.dropped)
    }
}
