package com.echo.xcast.realtime.video

import org.junit.Assert.*
import org.junit.Test

class BoundedVideoOutputTest {
    @Test fun sixtyFpsDoesNotWaitForEachFortyMillisecondDeadline() {
        val queue = BoundedVideoOutput()
        val visible = mutableListOf<Int>()
        var highWater = 0
        val release: (BoundedVideoOutput.Frame, Boolean) -> Unit = { frame, render ->
            assertTrue(render); visible += frame.index
        }
        repeat(60) { index ->
            val now = index * 16_667L
            queue.drain(now, release = release)
            queue.offer(index, now, now, 40_000, release)
            highWater = maxOf(highWater, queue.size)
        }
        for (tick in 60..63) queue.drain(tick * 16_667L, release = release)
        assertEquals((0 until 60).toList(), visible)
        assertEquals(3, highWater)
        assertEquals(0, queue.size)
    }

    @Test fun slowWorkerDropsOnlyObsoleteDecodedPicturesAndBoundsOwnership() {
        val queue = BoundedVideoOutput()
        val released = mutableListOf<Pair<Int, Boolean>>()
        val release: (BoundedVideoOutput.Frame, Boolean) -> Unit = { frame, render -> released += frame.index to render }
        repeat(10) { queue.offer(it, it.toLong(), it * 1000L, 40_000, release) }
        assertEquals(4, queue.size)
        queue.drain(100_000, release = release)
        assertEquals((0..9).toList(), released.map { it.first })
        assertEquals(listOf(9), released.filter { it.second }.map { it.first })
    }

    @Test fun changingEstimateKeepsOrderWithoutExtendingDeadlinesAndMuteReleasesNow() {
        val queue = BoundedVideoOutput()
        val released = mutableListOf<Pair<BoundedVideoOutput.Frame, Boolean>>()
        val release: (BoundedVideoOutput.Frame, Boolean) -> Unit = { frame, render -> released += frame to render }
        queue.offer(1, 100, 1000, 40_000, release)
        queue.offer(2, 200, 2000, 0, release)
        queue.drain(3000, release = release)
        assertTrue(released.isEmpty())
        queue.drain(3000, force = true, release = release)
        assertEquals(listOf(41_000L, 41_000L), released.map { it.first.dueUs })
        assertEquals(listOf(false, true), released.map { it.second })
        queue.offer(3, 300, 4000, 40_000, release)
        queue.clear() // Codec flush already returned every index.
        queue.drain(100_000, release = release)
        assertEquals(2, released.size)
    }
}
