package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.AudioCodec
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.AudioSampleQueue
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoSampleQueue

import org.junit.Assert.*
import org.junit.Test

class LocalOutputDelayTest {
    @Test fun opusHoldKeepsPacketsWithoutChangingArrivalOrReorderPolicy() {
        val queue = AudioSampleQueue(1, AudioCodec.OPUS)
        queue.setOutputDelayBudgetUs(200_000, 0)
        repeat(20) { sequence -> queue.offer(AudioRtp(sequence, sequence * 480L, 1, byteArrayOf(1), AudioCodec.OPUS), sequence * 10_000L) }
        assertEquals(20, queue.size)
        val first = requireNotNull(queue.peek(200_000))
        assertEquals(0L, first.receivedUs)
        assertFalse(first.discontinuity)
        queue.setOutputDelayBudgetUs(0, 200_000)
        assertNotNull(queue.peek(200_000))
        queue.setOutputDelayBudgetUs(0, 400_001)
        assertNull(queue.peek(400_001))
    }

    @Test fun videoHoldPreservesReferenceChainAndAbsoluteNetworkDeadline() {
        for (adaptive in listOf(false, true)) {
            var requests = 0
            val queue = VideoSampleQueue({ requests++ }, { fail("No fatal") }, adaptiveTransport = adaptive)
            queue.setOutputDelayBudgetUs(200_000, 0)
            queue.offer(VideoAccessUnit(byteArrayOf(1), 0, true, 0), 0)
            val idr = queue.remove()
            queue.reportDecoded(idr.epoch, 1)
            repeat(12) { index ->
                val at = 10_000L + index * 10_000L
                queue.offer(VideoAccessUnit(byteArrayOf(1), at, false, at), at)
            }
            assertEquals(12, queue.size)
            val first = requireNotNull(queue.peek(210_000))
            assertEquals(idr.epoch, first.epoch)
            assertEquals(10_000L, first.unit.receivedUs)
            if (adaptive) assertEquals(10_000 + TransportBudget.NORMAL.receiverUs, first.deadlineUs)
            assertEquals(0, requests)
            queue.setOutputDelayBudgetUs(0, 210_000)
            assertNotNull(queue.peek(210_000))
            queue.setOutputDelayBudgetUs(0, 410_001)
            queue.tick(410_001)
            assertEquals(0, queue.size)
            assertTrue(requests > 0)
        }
    }

    @Test fun allowanceIsBoundedAndRepeatedUpdatesCannotRefreshDrainDeadline() {
        val delay = LocalOutputDelay()
        assertEquals(0L, delay.value(0))
        delay.update(200_000, 0)
        delay.update(0, 10)
        delay.update(0, 100_000)
        assertEquals(200_000L, delay.value(200_009))
        assertEquals(0L, delay.value(200_010))
        try { delay.update(200_001, 0); fail("Unbounded hold") } catch (_: IllegalArgumentException) { }
    }
}
