package app.castora.media

import org.junit.Assert.*
import org.junit.Test

class AvcStartupFramesTest {
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65)
    private val predicted = byteArrayOf(0, 0, 1, 0x41)

    @Test fun staticPictureCanDrainWithoutAnotherIncomingFrame() {
        val startup = AvcStartupFrames()
        startup.offer(predicted, 1)
        assertTrue(startup.isEmpty)
        startup.offer(idr, 2)
        val output = mutableListOf<Long>()
        assertTrue(startup.drain { bytes, pts -> assertArrayEquals(idr, bytes); output += pts })
        assertEquals(listOf(2L), output)
        assertTrue(startup.isEmpty)
    }

    @Test fun latestKeyframeKeepsOnlyItsOwnContiguousPrefix() {
        val startup = AvcStartupFrames()
        startup.offer(idr, 1)
        startup.offer(predicted, 2)
        startup.offer(byteArrayOf(0, 0, 1, 0x65), 3)
        startup.offer(predicted, 4)
        val output = mutableListOf<Long>()
        assertTrue(startup.drain { _, pts -> output += pts })
        assertEquals(listOf(3L, 4L), output)
        startup.offer(idr, 5)
        startup.clear()
        assertTrue(startup.isEmpty)
    }

    @Test fun overflowRetainsTheFirstPictureAndRequiresANewKeyframeAfterReplay() {
        val startup = AvcStartupFrames()
        startup.offer(idr, 0)
        repeat(75) { startup.offer(predicted, it + 1L) }
        val output = mutableListOf<Long>()
        assertFalse(startup.drain { _, pts -> output += pts })
        assertEquals((0L..59L).toList(), output)
        startup.offer(idr, 80)
        startup.offer(ByteArray(4_194_304), 81)
        assertFalse(startup.drain { _, pts -> assertEquals(80L, pts) })
    }
}
