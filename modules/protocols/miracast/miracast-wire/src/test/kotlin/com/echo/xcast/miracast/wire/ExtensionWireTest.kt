package com.echo.xcast.miracast.wire

import org.junit.Assert.*
import org.junit.Test

class ExtensionWireTest {
    @Test fun uibcIndependentKeyboardAndPointerVectorsSurviveEverySplit() {
        val keyboard = byteArrayOf(0, 1, 0, 18, 1, 0, 0, 0, 8, 0, 0, 0x4f, 0, 0, 0, 0, 0, 0)
        val pointer = byteArrayOf(0, 0, 0, 14, 0, 0, 6, 1, 0, 0x01, 0x23, 0x02, 0x34, 0)
        assertArrayEquals(keyboard, UibcCodec.encode(UibcEvent.Keyboard(0, setOf(79))))
        assertArrayEquals(pointer, UibcCodec.encode(UibcEvent.Pointer(0, 291, 564)))
        val bytes = keyboard + pointer
        for (split in bytes.indices) {
            val framer = UibcFramer()
            val events = framer.feed(bytes.copyOfRange(0, split)) + framer.feed(bytes.copyOfRange(split, bytes.size))
            assertEquals(listOf(UibcEvent.Keyboard(0, setOf(79)), UibcEvent.Pointer(0, 291, 564)), events)
        }
    }
    @Test fun uibcRejectsUnnegotiatedDescriptorsOversizeAndMultiplePointers() {
        val key = UibcCodec.encode(UibcEvent.Keyboard(0, emptySet())).apply { this[6] = 1 }
        assertTrue(runCatching { UibcCodec.decode(key) }.isFailure)
        val pointer = UibcCodec.encode(UibcEvent.Pointer(0, 1, 2)).apply { this[7] = 2 }
        assertTrue(runCatching { UibcCodec.decode(pointer) }.isFailure)
        assertTrue(runCatching { UibcFramer().feed(byteArrayOf(0, 0, 0x20, 0)) }.isFailure)
    }
    @Test fun uibcCapabilitiesIntersectWithoutInventingCategories() {
        val remote = UibcCapabilities.parse("input_category_list=GENERIC; generic_cap_list=SingleTouch; hidc_cap_list=none; port=1234")
        assertEquals(UibcCapabilities(touch = true, port = 1234), remote)
        assertEquals(remote, UibcCapabilities.parse(remote.encode()))
        assertFalse(UibcCapabilities.SUPPORTED.intersect(remote).keyboard)
        assertTrue(runCatching { UibcCapabilities.parse(remote.encode() + "; port=1") }.isFailure)
    }
    @Test fun compoundValidationIncludesTrailingSdesAndUnknownPackets() {
        val report = Rtcp.senderReport(123, 0, 456, 7, 8)
        val sr = RtcpCodec.decode(report).first() as RtcpCodec.Sr
        assertEquals(2_208_988_800L, sr.ntpSeconds); assertEquals(7L, sr.packets)
        val unknown = byteArrayOf(0x80.toByte(), 210.toByte(), 0, 0)
        assertTrue(RtcpCodec.decode(report + unknown).last() is RtcpCodec.Unknown)
        assertTrue(runCatching { RtcpCodec.decode(report.copyOf(report.size - 1)) }.isFailure)
        val broken = report.copyOf().apply { this[37] = 127 }
        assertTrue(runCatching { RtcpCodec.decode(broken) }.isFailure)
        assertEquals(listOf(123L), (RtcpCodec.decode(report + Rtcp.bye(123)).last() as RtcpCodec.Bye).sources)
    }
    @Test fun rttRequiresKnownSenderReportAndResetsAtSourceBoundary() {
        val rtt = RtcpRoundTrip()
        assertNull(rtt.milliseconds(17, 0, 1000))
        rtt.record(0, 0); assertNull(rtt.milliseconds(0, 0, 1000))
        rtt.record(17, 1_000_000)
        assertEquals(500L, rtt.milliseconds(17, 32768, 2_000_000))
        assertNull(rtt.milliseconds(17, 65536, 1_100_000))
        rtt.reset(); assertNull(rtt.milliseconds(17, 0, 2_000_000))
    }
    @Test fun foreignTrailingSourceCannotTeachAnRtcpPort() {
        val sr = Rtcp.senderReport(123, 0, 0, 0, 0)
        assertNotNull(com.echo.xcast.miracast.transport.RtcpReports.senderReport(sr, sr.size, 123))
        val mixed = sr + Rtcp.bye(456)
        assertNull(com.echo.xcast.miracast.transport.RtcpReports.senderReport(mixed, mixed.size, 123))
        assertNull(com.echo.xcast.miracast.transport.RtcpReports.senderReport(sr, sr.size, null))
    }
    @Test fun hdcpPrivateDataHasFixedMarkersAndPreservesUnsignedCounters() {
        assertArrayEquals(ByteArray(16) { if (it % 2 == 1) 1 else 0 }, HdcpPes.encode(0, 0))
        for (stream in listOf(0, 1, Int.MIN_VALUE, -1)) for (input in listOf(0L, 1L, Long.MIN_VALUE, -1L))
            assertEquals(stream to input, HdcpPes.decode(HdcpPes.encode(stream, input)))
        assertTrue(runCatching { HdcpPes.decode(ByteArray(16)) }.isFailure)
    }
}
