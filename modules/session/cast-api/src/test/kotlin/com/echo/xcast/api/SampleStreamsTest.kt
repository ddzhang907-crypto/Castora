package com.echo.xcast.api

import org.junit.Assert.*
import org.junit.Test

class SampleStreamsTest {
    @Test fun poolDoesNotRecycleWhileBorrowedOrGrowPastBudget() {
        val pool = SampleBufferPool(128, 1)
        val first = pool.acquire()!!
        val original = first.buffer
        original.put(9)
        assertNull(pool.acquire())
        first.close(); first.close()
        val second = pool.acquire()!!
        assertSame(original, second.buffer)
        assertEquals(0, second.buffer.position())
        assertEquals(128, second.buffer.limit())
        pool.close()
        assertTrue(second.buffer.isDirect)
        second.close()
        assertNull(pool.acquire())
    }

    @Test fun codecConfigurationIsAnImmutableValue() {
        val input = byteArrayOf(1, 2)
        val config = CodecConfig(input)
        input[0] = 8
        config.copyBytes()[1] = 9
        assertEquals(CodecConfig(byteArrayOf(1, 2)), config)
    }
}
