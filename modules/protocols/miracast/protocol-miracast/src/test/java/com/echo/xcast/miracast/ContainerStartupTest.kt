package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.miracast.transport.ContainerRegistry
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ContainerStartupTest {
    @Test fun decodedStreamKeepsSchedulingBurstsBeyond100msWithoutNewEpoch() = Fixture().use { f ->
        f.offer(1); val first = f.read() as ContainerReadResult.Data
        f.reader.onVideoFrameDecoded()
        for (age in listOf(100_466L, 400_000L, 800_000L, 1_499_999L)) {
            val received = f.now
            f.offer(2); f.now += age
            val data = f.read() as ContainerReadResult.Data
            assertEquals(received, data.receivedTimeUs)
            assertEquals(first.epoch, data.epoch); assertFalse(data.discontinuity)
        }
        assertEquals(0L, f.producer.discardedChunks)
    }
    private class Fixture : AutoCloseable {
        var now = 1L
        val logs = mutableListOf<String>()
        val registry = ContainerRegistry { now }
        val producer = registry.create({}, {}, logs::add)
        val reader = registry.open(producer.id)
        val buffer = ByteBuffer.allocate(ContainerRegistry.MAX_CHUNK_BYTES)
        fun offer(value: Int, received: Long = now) = producer.offer(byteArrayOf(value.toByte()), received)
        fun read() = reader.read(buffer, 0)
        override fun close() { reader.close(); producer.close() }
    }

    @Test fun coldDemuxRetainsInitialBurstAndReadsImmediatelyWithoutWaitingToFill() = Fixture().use { f ->
        f.now = 16_000_000 // The window starts at first RTP, never at SETUP or reader readiness.
        assertEquals(ContainerReadResult.Timeout, f.read())
        f.offer(1)
        f.now += 150_000; f.offer(2)
        f.now += 100_000; f.offer(3)
        f.now += 400_000 // Cold demux/decoder handoff can exceed the former 500ms window.
        for (i in 1..3) {
            val data = f.read() as ContainerReadResult.Data
            assertEquals(i, f.buffer.get().toInt())
            assertEquals(listOf(16_000_000L, 16_150_000L, 16_250_000L)[i - 1], data.receivedTimeUs)
            assertNull(data.reason)
        }
        assertEquals(0L, f.producer.discardedChunks)
        assertEquals(ContainerReadResult.Timeout, f.read())
        assertEquals(0, f.logs.count { "event=begin" in it })
    }

    @Test fun decodedFrameWaitsForOldTsToDrainThenLiveAgeIsRestored() = Fixture().use { f ->
        f.offer(1); f.now = 200_001; f.offer(2)
        f.reader.onVideoFrameDecoded()
        assertFalse(f.logs.any { "reason=CAUGHT_UP" in it })
        assertEquals(1L, (f.read() as ContainerReadResult.Data).receivedTimeUs)
        assertEquals(1, f.logs.count { "reason=CAUGHT_UP" in it })
        f.now += 1_500_001
        assertEquals(ContainerReadResult.Timeout, f.read())
        f.offer(3)
        assertEquals(ContainerDiscontinuity.BUFFER_DISCARD, (f.read() as ContainerReadResult.Data).reason)
        assertTrue(f.logs.any { "reason=AGE" in it && "ageLimitUs=1500000" in it })
    }

    @Test fun noDecodedFrameStillExpiresAtFixedDeadlineAndNeverRearms() = Fixture().use { f ->
        f.offer(1)
        f.now = 2_950_001; f.offer(2)
        f.now = 3_000_002
        assertEquals(2_950_001L, (f.read() as ContainerReadResult.Data).receivedTimeUs)
        assertEquals(2, f.buffer.get().toInt())
        assertEquals(1L, f.producer.discardedChunks)
        f.offer(3); f.reader.setVideoRecoveryNeeded(false)
        f.now += 1_500_001
        assertEquals(ContainerReadResult.Timeout, f.read())
        assertEquals(0, f.logs.count { "event=begin" in it })
        assertEquals(1, f.logs.count { "event=end reason=DEADLINE" in it })
    }

    @Test fun networkGapIsStillDeliveredAndCannotRenewTheWindow() = Fixture().use { f ->
        f.offer(1)
        f.now = 150_001
        f.producer.discontinuity(ContainerDiscontinuity.PACKET_LOSS); f.offer(2)
        assertNull((f.read() as ContainerReadResult.Data).reason)
        assertEquals(ContainerDiscontinuity.PACKET_LOSS, (f.read() as ContainerReadResult.Data).reason)
        f.now = 2_950_001; f.offer(3)
        f.now = 4_500_002
        assertEquals(ContainerReadResult.Timeout, f.read())
        assertEquals(0, f.logs.count { "event=begin" in it })
    }

    @Test fun capacityAndSourceResetStillEndRetentionAndPreserveBoundaries() {
        for (capacity in listOf(true, false)) Fixture().use { f ->
            f.offer(1)
            if (capacity) repeat(129) { f.producer.offer(ByteArray(ContainerRegistry.MAX_CHUNK_BYTES), f.now) }
            else { f.producer.discontinuity(ContainerDiscontinuity.SOURCE_RESET); f.offer(2) }
            val reason = if (capacity) ContainerDiscontinuity.BUFFER_DISCARD else ContainerDiscontinuity.SOURCE_RESET
            assertEquals(reason, (f.read() as ContainerReadResult.Data).reason)
            assertTrue(f.producer.discardedChunks > 0)
            f.offer(3); f.now += 1_500_001
            assertEquals(ContainerReadResult.Timeout, f.read())
            assertEquals(0, f.logs.count { "event=begin" in it })
        }
    }

    @Test fun diagnosticIsBoundedAndShortSessionsHaveFinalCounts() {
        val f = Fixture()
        f.reader.onVideoFrameDecoded()
        repeat(50) { f.offer(1); f.now += 1_500_001; f.read() }
        f.close()
        assertTrue(f.logs.count { "TS queue discard" in it } in 1..3)
        assertEquals(1, f.logs.count { "TS queue closed localDiscard=50 ageDiscard=50" in it })
    }
}
