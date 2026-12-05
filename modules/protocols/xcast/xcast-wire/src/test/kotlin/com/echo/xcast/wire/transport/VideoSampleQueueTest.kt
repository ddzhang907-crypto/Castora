package com.echo.xcast.wire.transport

import org.junit.Assert.*
import org.junit.Test

class VideoSampleQueueTest {
    @Test fun liveControlCanSurviveMediaOutageWithoutRetainingOldFrames() {
        var requests = 0
        val queue = VideoSampleQueue({ requests++ }, { fail("Control session owns disconnect") }, false)
        queue.offer(frame(0, true), 0)
        queue.tick(500_000)
        queue.offer(frame(510_000, true), 510_000)
        queue.tick(1_010_000)
        for (second in 2..10) queue.tick(second * 1_000_000L)
        assertEquals(0, queue.byteSize)
        assertTrue(requests >= 2)
        queue.offer(frame(11_000_000, true), 11_000_000)
        val recovered = queue.remove()
        queue.reportDecoded(recovered.epoch, 11_001_000)
        assertTrue(queue.hasDecoded)
    }
    @Test fun decodedStaticPictureDoesNotNeedFurtherFramesToStayConnected() {
        val queue = VideoSampleQueue({ fail("Static image must not request IDR") }, { fail("Static image is not a disconnect") })
        queue.offer(frame(0, true), 0)
        val first = queue.remove()
        queue.reportDecoded(first.epoch, 1000)
        for (second in 1..600) {
            queue.tick(second * 1_000_000L)
            assertTrue(queue.hasDecoded)
        }
        queue.offer(frame(601_000_000), 601_000_000)
        assertFalse(queue.remove().discontinuity)
    }
    private fun frame(at: Long, key: Boolean = false, bytes: Int = 100) = VideoAccessUnit(ByteArray(bytes), at, key, at)
    @Test fun repeatedIdrDoesNotResetTheDecoderWithinOneRecoveryEpoch() {
        val queue = VideoSampleQueue({}, {})
        queue.offer(frame(0, true), 0)
        val first = queue.remove()
        queue.offer(frame(30_000, true), 30_000)
        val second = queue.remove()
        assertTrue(first.discontinuity)
        assertFalse(second.discontinuity)
        assertEquals(first.epoch, second.epoch)
    }
    @Test fun coldDecoderKeepsDependentFramesUntilCaughtUpAndThenUsesNormalBounds() {
        var requests = 0
        val queue = VideoSampleQueue({ requests++ }, { fail("Unexpected fatal") })
        queue.offer(frame(0, true), 0)
        val idr = queue.remove()
        (1..8).forEach { queue.offer(frame(it * 30_000L), it * 30_000L) }
        queue.reportDecoded(idr.epoch, 250_000)
        assertEquals(8, queue.size)
        repeat(6) { queue.remove() }
        queue.tick(251_000)
        assertEquals(2, queue.size)
        queue.tick(350_001)
        assertEquals(0, queue.size); assertTrue(requests > 0)
    }
    @Test fun retryCannotExtendRecoveryWindowAndTwoFailuresTerminate() {
        var fatals = 0
        val queue = VideoSampleQueue({}, { fatals++ })
        queue.offer(frame(0, true), 0)
        queue.offer(frame(400_000, true), 400_000)
        queue.tick(500_000)
        assertEquals(0, queue.size)
        queue.offer(frame(510_000, true), 510_000)
        queue.tick(1_010_000)
        assertEquals(1, fatals)
        queue.offer(frame(1_020_000, true), 1_020_000)
        assertEquals(0, queue.size)
    }
    @Test fun successfulDecodeBreaksTheConsecutiveRecoveryFailureStreak() {
        var fatals = 0
        val queue = VideoSampleQueue({}, { fatals++ })
        queue.offer(frame(0, true), 0)
        queue.tick(500_000)
        queue.offer(frame(510_000, true), 510_000)
        val idr = queue.remove()
        queue.reportDecoded(idr.epoch, 520_000)
        queue.discontinuity(530_000)
        queue.offer(frame(540_000, true), 540_000)
        queue.tick(1_040_000)
        assertEquals(0, fatals)
        queue.offer(frame(1_050_000, true), 1_050_000)
        queue.tick(1_550_000)
        assertEquals(1, fatals)
    }
    @Test fun queueOverflowDropsWholePredictionChainAndStaleFeedbackCannotUnlockIt() {
        val queue = VideoSampleQueue({}, {})
        queue.offer(frame(1, true, 4 * 1024 * 1024), 1)
        queue.offer(frame(2, false, 4 * 1024 * 1024), 2)
        queue.offer(frame(3), 3)
        assertEquals(0, queue.size); assertEquals(0, queue.byteSize)
        queue.reportDecoded(1, 4)
        queue.offer(frame(4), 4); assertEquals(0, queue.size)
        queue.offer(frame(5, true), 5)
        assertTrue(requireNotNull(queue.peek(5)).epoch > 1)
    }
}
