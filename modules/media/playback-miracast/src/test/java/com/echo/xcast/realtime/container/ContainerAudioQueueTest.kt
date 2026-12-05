package com.echo.xcast.realtime.container

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ContainerAudioQueueTest {
    private class Fixture : AutoCloseable {
        var now = 1_000_000L
        val logs = mutableListOf<String>()
        val source = ExtractedSamples({}, { now }, diagnostic = logs::add)
        val queue = source.track(96).apply {
            format(MediaTrack("audio/mp4a-latm", 48000, sampleRate = 48000, channels = 2))
        }
        val lease = source.open(96)
        val buffer = ByteBuffer.allocate(16)
        val epoch = (lease.read(buffer, 0) as SampleReadResult.FormatChanged).streamEpoch
        fun offer(value: Int, age: Long = 0) = queue.offer(byteArrayOf(value.toByte()), value.toLong(), true, now - age)
        fun read() = lease.read(buffer, 0)
        fun sample(value: Int, gap: Boolean): SampleInfo {
            val info = (read() as SampleReadResult.Sample).info
            assertEquals(value, buffer.get().toInt()); assertEquals(epoch, info.streamEpoch)
            assertEquals(gap, info.discontinuity)
            return info
        }
        override fun close() = source.close()
    }

    @Test fun shortSchedulingDelayKeepsOriginalArrivalAndDecoderEpoch() = Fixture().use { f ->
        f.offer(1, 60_000)
        val info = f.sample(1, false)
        assertEquals(f.now - 60_000, info.receivedTimeUs)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertTrue(f.logs.none { it.contains("AGE") })
    }

    @Test fun staleIncomingDoesNotEraseFreshAudioBeforeTheGap() = Fixture().use { f ->
        f.offer(1); f.offer(2, 350_000); f.offer(3)
        f.sample(1, false); f.sample(3, true)
        f.offer(4); f.sample(4, false)
        assertTrue(f.logs.any { it.contains("action=drop_incoming reason=INCOMING_AGE") && it.contains("discarded=1") })
    }

    @Test fun producerDropsOnlyExpiredPrefixAndMarksFirstRetainedSample() = Fixture().use { f ->
        f.offer(1); f.now += 280_000; f.offer(2)
        f.now += 40_000; f.offer(3)
        val info = f.sample(2, true)
        assertEquals(f.now - 40_000, info.receivedTimeUs)
        f.sample(3, false)
        assertTrue(f.logs.any { it.contains("reason=QUEUED_AGE") && it.contains("discarded=1") && it.contains("discardedOldestAgeUs=320000") })
    }

    @Test fun capacityPressureRetains48NewestSamplesWithoutEpochReset() = Fixture().use { f ->
        repeat(52) { f.offer(it + 1) }
        for (value in 5..52) f.sample(value, value == 5)
        assertEquals(SampleReadResult.Timeout, f.read())
        f.offer(53); f.sample(53, false)
        assertTrue(f.logs.any { it.contains("action=drop_prefix reason=CAPACITY") })
        assertTrue(f.logs.none { it.contains("action=reset") && !it.contains("FORMAT_CHANGE") })
    }

    @Test fun deliveryRechecksReorderedArrivalWithoutConsumingGapOnSmallBuffer() = Fixture().use { f ->
        f.offer(1); f.offer(2, 290_000); f.offer(3)
        f.now += 20_000
        f.sample(1, false)
        assertTrue(f.lease.read(ByteBuffer.allocate(0), 0) is SampleReadResult.BufferTooSmall)
        f.sample(3, true)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertTrue(f.logs.any { it.contains("reason=READ_AGE") && it.contains("discarded=1") })
    }

    @Test fun gapSurvivesEmptyQueueAndLaterTransportLossButHardResetStillClears() = Fixture().use { f ->
        f.offer(1); f.now += 300_001
        assertEquals(SampleReadResult.Timeout, f.read())
        assertEquals(SampleReadResult.Timeout, f.read())
        f.queue.discontinuity(soft = true, reason = "PID_CONTINUITY")
        f.offer(2); f.sample(2, true)
        f.offer(3)
        f.queue.discontinuity(reason = "SOURCE_RESET")
        val reset = f.read() as SampleReadResult.FormatChanged
        assertTrue(reset.streamEpoch > f.epoch)
        assertEquals(SampleReadResult.Timeout, f.read())
        f.offer(4)
        val sample = f.read() as SampleReadResult.Sample
        assertEquals(reset.streamEpoch, sample.info.streamEpoch)
        assertFalse(sample.info.discontinuity)
        assertTrue(f.logs.any { it.contains("action=reset reason=SOURCE_RESET") && it.contains("discarded=1") })
    }

    @Test fun actualFormatChangeClearsOldAudioAndAdvancesGeneration() = Fixture().use { f ->
        f.offer(1)
        f.queue.format(MediaTrack("audio/raw", 44100, sampleRate = 44100, channels = 2))
        val format = f.read() as SampleReadResult.FormatChanged
        assertEquals("audio/raw", format.track.mimeType)
        assertEquals(2L, format.track.formatGeneration)
        assertTrue(format.streamEpoch > f.epoch)
        assertEquals(SampleReadResult.Timeout, f.read())
    }
}
