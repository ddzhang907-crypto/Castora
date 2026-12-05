package com.echo.xcast.realtime.container

import com.echo.xcast.realtime.video.VideoStartupLease

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ContainerVideoRecoveryTest {
    private class Fixture(mime: String = "video/avc") : AutoCloseable {
        var now = 1L
        val feedback = mutableListOf<Boolean>()
        val logs = mutableListOf<String>()
        val source = ExtractedSamples({}, { now }, feedback::add, logs::add, awaitInitialVideo = true)
        val track = source.track(1).apply { format(MediaTrack(mime, 90000)) }
        val lease = source.open(1) as VideoStartupLease
        var buffer = ByteBuffer.allocate(16)
        val epoch = (read() as SampleReadResult.FormatChanged).streamEpoch
        fun offer(key: Boolean = false, received: Long = now, value: Int = 1, size: Int = 1) =
            track.offer(ByteArray(size) { value.toByte() }, value.toLong(), key, received)
        fun read() = lease.read(buffer, 0)
        fun sample(value: Int = 1): SampleInfo {
            val info = (read() as SampleReadResult.Sample).info
            assertEquals(value, buffer.get().toInt())
            return info
        }
        fun start() {
            offer(key = true)
            val info = sample()
            lease.videoSampleSubmitted(info); lease.videoFrameDecoded(info.streamEpoch)
        }
        override fun close() = source.close()
    }

    @Test fun avcAndHevcSchedulingBurstsUpToWeakBudgetDoNotFlushOrWaitForIdr() {
        for (mime in listOf("video/avc", "video/hevc")) Fixture(mime).use { f ->
            f.start(); f.now = 5_000_000
            for (age in listOf(100_466L, 400_000L, 800_000L, 1_499_999L)) {
                f.offer(received = f.now - age)
                val info = f.sample()
                assertEquals(f.now - age, info.receivedTimeUs)
                assertEquals(f.epoch, info.streamEpoch)
            }
            assertEquals(listOf(true, false), f.feedback)
            assertEquals(SampleReadResult.Timeout, f.read())
        }
    }

    @Test fun staleIncomingReferencePreservesPrecedingCompleteFramesButRequiresNewIdr() = Fixture().use { f ->
        f.start(); f.now = 5_000_000
        f.offer(value = 2)
        f.offer(received = f.now - 1_500_001, value = 3)
        f.offer(value = 4)
        assertEquals(f.epoch, f.sample(2).streamEpoch)
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, f.read())
        f.offer(key = true, value = 5)
        assertTrue(f.sample(5).keyFrame)
        assertEquals(listOf(true, false, true, false), f.feedback)
    }

    @Test fun transportGapPreservesCompletePrefixAndOnlyNewIdrStartsNextEpoch() {
        for (reason in listOf(ContainerDiscontinuity.PACKET_LOSS, ContainerDiscontinuity.BUFFER_DISCARD)) Fixture().use { f ->
            f.offer(key = true, value = 1); f.offer(value = 2)
            repeat(20) { f.source.discontinuity(reason); f.offer(value = 3) }
            f.offer(key = true, value = 4); f.offer(value = 5)
            assertEquals(f.epoch, f.sample(1).streamEpoch)
            assertEquals(f.epoch, f.sample(2).streamEpoch)
            val next = f.read() as SampleReadResult.FormatChanged
            assertEquals(f.epoch + 1, next.streamEpoch)
            assertTrue(f.lease.read(ByteBuffer.allocate(0), 0) is SampleReadResult.BufferTooSmall)
            val idr = f.sample(4)
            assertTrue(idr.keyFrame); assertTrue(idr.discontinuity); assertEquals(next.streamEpoch, idr.streamEpoch)
            assertEquals(next.streamEpoch, f.sample(5).streamEpoch)
            assertEquals(listOf(true, false, true, false), f.feedback)
        }
    }

    @Test fun sourceResetAndFormatChangeDiscardOldPrefixAndInvalidateDecodedFeedback() {
        for (format in listOf(false, true)) Fixture().use { f ->
            var decoded = 0; f.source.onVideoFrameDecoded = { decoded++ }
            f.offer(key = true)
            if (format) f.track.format(MediaTrack("video/hevc", 90000))
            else f.source.discontinuity(ContainerDiscontinuity.SOURCE_RESET)
            val next = f.read() as SampleReadResult.FormatChanged
            assertEquals(f.epoch + 1, next.streamEpoch)
            assertEquals(SampleReadResult.Timeout, f.read())
            f.lease.videoFrameDecoded(f.epoch); assertEquals(0, decoded)
            f.offer(key = true); val info = f.sample()
            f.lease.videoSampleSubmitted(info); f.lease.videoFrameDecoded(info.streamEpoch)
            f.lease.videoFrameDecoded(info.streamEpoch)
            assertEquals(1, decoded)
        }
    }

    @Test fun localBytePressureKeepsLatestCompleteIdrSuffixWithoutAnotherRequest() = Fixture().use { f ->
        val size = 2 * 1024 * 1024
        f.buffer = ByteBuffer.allocate(size)
        f.offer(key = true, value = 1, size = size); f.offer(value = 2, size = size)
        f.now = 40_001
        f.offer(key = true, value = 3, size = size); f.offer(value = 4, size = size)
        f.offer(value = 5)
        val next = f.read() as SampleReadResult.FormatChanged
        val idr = f.sample(3)
        assertTrue(idr.keyFrame); assertEquals(40_001L, idr.receivedTimeUs)
        assertEquals(next.streamEpoch, idr.streamEpoch)
        f.sample(4); f.sample(5)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertEquals(listOf(true, false), f.feedback)
        assertTrue(f.logs.any { "retained IDR reason=BYTE_CAPACITY" in it })
    }

    @Test fun  burstOf192FramesSurvivesAnd193WithoutNewIdrHitsHardBound() = Fixture().use { f ->
        f.offer(key = true); repeat(191) { f.offer() }
        assertEquals(listOf(true, false), f.feedback)
        f.offer()
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertEquals(listOf(true, false, true), f.feedback)
        assertTrue(f.logs.any { "reason=SAMPLE_CAPACITY" in it && "queued=192" in it })
    }

    @Test fun eightMebibyteQueueCapIsIndependentOfFourMebibyteSingleAuLimit() = Fixture().use { f ->
        f.offer(key = true, size = 4 * 1024 * 1024)
        f.offer(size = 4 * 1024 * 1024)
        assertEquals(listOf(true, false), f.feedback)
        f.offer()
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertEquals(listOf(true, false, true), f.feedback)
    }

    @Test fun periodicIdrCannotExtendFixedThreeSecondRecoveryWindow() = Fixture().use { f ->
        f.offer(key = true)
        f.now = 2_800_001; f.offer(key = true, value = 2)
        f.now = 3_000_002
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, f.read())
        f.offer(key = true, value = 3)
        assertEquals(f.now, f.sample(3).receivedTimeUs)
        assertEquals(listOf(true, false, true, false), f.feedback)
    }

    @Test fun expiredReferenceCannotBeHiddenByNewerIdrOrSmallReadBuffer() = Fixture().use { f ->
        f.offer(key = true); f.offer(value = 2)
        f.now = 1_400_001; f.offer(key = true, value = 3); f.offer(value = 4)
        f.now = 1_600_001
        f.sample(1)
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertTrue(f.lease.read(ByteBuffer.allocate(0), 0) is SampleReadResult.BufferTooSmall)
        f.sample(3); f.sample(4)
        assertEquals(listOf(true, false), f.feedback)
    }

    @Test fun coldIdrUsesOriginalThreeSecondAgeAndAudioRetainsIndependentBudget() = Fixture().use { f ->
        f.now = 2_900_001; f.offer(key = true, received = 1)
        assertEquals(1L, f.sample().receivedTimeUs)
        val audio = f.source.track(2).apply { format(MediaTrack("audio/raw", 48000)) }
        val lease = f.source.open(2); lease.read(f.buffer, 0)
        audio.offer(byteArrayOf(1), 0, true, f.now)
        f.now += 300_001
        assertEquals(SampleReadResult.Timeout, lease.read(f.buffer, 0))
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        f.offer(key = true, received = f.now - 3_000_001)
        assertEquals(SampleReadResult.Timeout, f.read())
    }

    @Test fun emptyQueueDoesNotEndRecoveryBeforeActualCurrentEpochOutput() = Fixture().use { f ->
        var decoded = 0; f.source.onVideoFrameDecoded = { decoded++ }
        f.offer(key = true); f.lease.videoSampleSubmitted(f.sample())
        assertFalse(f.logs.any { "reason=CAUGHT_UP" in it })
        f.lease.videoFrameDecoded(f.epoch - 1)
        assertFalse(f.logs.any { "reason=CAUGHT_UP" in it })
        f.lease.videoFrameDecoded(f.epoch); f.lease.videoFrameDecoded(f.epoch)
        assertEquals(1, decoded)
        assertEquals(1, f.logs.count { "reason=CAUGHT_UP" in it })
    }

    @Test fun repeatedLossAndLongSilenceCoalesceRequestsWithoutClosingLiveSession() = Fixture().use { f ->
        f.start()
        repeat(50) { f.source.discontinuity(ContainerDiscontinuity.PACKET_LOSS); f.now += 1_000_000; f.offer() }
        assertTrue(f.read() is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, f.read())
        assertEquals(listOf(true, false, true), f.feedback)
        f.offer(key = true); assertTrue(f.sample().keyFrame)
        assertEquals(listOf(true, false, true, false), f.feedback)
    }
}
