package com.echo.xcast.sender.media
import org.junit.Assert.*
import org.junit.Test
class ByteRangeTest {
    @Test fun supportsLargeOpenAndSuffixRanges() {
        val size = 5_000_000_000L
        assertEquals(ByteRange(4_000_000_000, size - 1, true), ByteRange.parse("bytes=4000000000-", size))
        assertEquals(ByteRange(size - 100, size - 1, true), ByteRange.parse("bytes=-100", size))
    }
    @Test fun rejectsInvalidRangesAndIgnoresMultipleRanges() {
        assertNull(ByteRange.parse("bytes=100-", 100))
        assertNull(ByteRange.parse("bytes=-0", 100))
        assertNull(ByteRange.parse("bytes=20-10", 100))
        assertEquals(ByteRange(0, 99, false), ByteRange.parse("bytes=0-2,5-7", 100))
    }
}
