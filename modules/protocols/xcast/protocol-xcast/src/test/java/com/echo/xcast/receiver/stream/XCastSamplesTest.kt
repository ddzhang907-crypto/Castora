package com.echo.xcast.receiver.stream

import com.echo.xcast.wire.AudioConfig
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.VideoAccessUnit

import com.echo.xcast.api.*
import com.echo.xcast.wire.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class XCastSamplesTest {
    private val config = MediaConfig(1, 40000, VideoConfig(1280, 720, 30, 3_000_000, 7, 0, "Z0IAH/QCgC3I", "aM48gA=="))
    @Test fun adaptiveAudioPreservesBatchesAcrossVideoRotationAndKeepsLegacyPolicy() {
        val registry = XCastSamples()
        val initial = config.copy(audio = AudioConfig(9, 0, "EZA="), realtimeV2 = true,
            performanceTiers = true, trackUpdates = true, adaptiveTransport = true)
        val producer = registry.create(initial, {}, {})
        assertEquals(AudioBuffering.BURST_TOLERANT, producer.input.audioBuffering)
        val audio = registry.open(producer.resource, 2)
        val buffer = ByteBuffer.allocate(32)
        audio.read(buffer, 0)
        val now = System.nanoTime() / 1000
        repeat(16) { producer.offerAudio(AudioRtp(it, it * 1024L, 9, byteArrayOf(1)), now) }
        producer.update(initial.copy(generation = 2, video = initial.video.copy(width = 720, height = 1280, ssrc = 11)))
        repeat(16) { index ->
            val sample = audio.read(buffer, 0) as SampleReadResult.Sample
            assertEquals(1, sample.info.formatGeneration)
            assertFalse(sample.info.discontinuity)
            assertEquals(index * 1024L * 1_000_000 / 48_000, sample.info.presentationTimeUs)
        }
        producer.close(); audio.close()
        val legacy = registry.create(initial.copy(adaptiveTransport = false), {}, {})
        assertEquals(AudioBuffering.ULTRA_LOW_LATENCY, legacy.input.audioBuffering)
        legacy.close()
    }
    @Test fun cumulativeFeedbackPreservesDecodedEvidenceWhenItReplacesFirstFrameEvent() {
        val registry = XCastSamples()
        val producer = registry.create(config, {}, { fail("Decoded picture must not expire") })
        val lease = registry.open(producer.resource, 1)
        val buffer = ByteBuffer.allocate(32)
        lease.read(buffer, 0)
        val now = System.nanoTime() / 1000
        producer.offer(VideoAccessUnit(byteArrayOf(0, 0, 0, 1, 0x65), 0, true, now), now)
        val sample = lease.read(buffer, 0) as SampleReadResult.Sample
        lease.reportPlayback(SamplePlaybackFeedback(sample.info.streamEpoch, 1, true))
        lease.reportPlayback(SamplePlaybackFeedback(sample.info.streamEpoch, 1, false,
            SamplePlaybackStatistics(now + 100, 1, 1, 0)))
        producer.tick(now + 600_000)
        assertTrue(producer.hasDecoded())
        producer.close(); lease.close()
    }
    @Test fun videoUpdatesRetainAudioLeaseSequenceAndGenerationThenAudioCanBeReadded() {
        val registry = XCastSamples()
        val initial = config.copy(audio = AudioConfig(9, 0, "EZA="), performanceTiers = true, realtimeV2 = true, trackUpdates = true)
        val producer = registry.create(initial, {}, {})
        val video = registry.open(producer.resource, 1)
        assertTrue(producer.readable.isCompleted) // Optional audio never blocks first video.
        val audio = registry.open(producer.resource, 2)
        val buffer = ByteBuffer.allocate(32)
        video.read(buffer, 0); audio.read(buffer, 0)
        val next = initial.copy(generation = 2, video = initial.video.copy(ssrc = 11))
        producer.update(next)
        assertEquals(2, (video.read(buffer, 0) as SampleReadResult.FormatChanged).track.formatGeneration)
        val now = System.nanoTime() / 1000
        producer.offerAudio(AudioRtp(40, 480, 9, byteArrayOf(1)), now)
        val sample = audio.read(buffer, 0) as SampleReadResult.Sample
        assertEquals(1, sample.info.formatGeneration); assertEquals(10_000, sample.info.presentationTimeUs)
        assertFalse(sample.info.discontinuity)
        val silent = next.copy(generation = 3, audio = null)
        producer.update(silent)
        assertEquals(SampleReadResult.Closed, audio.read(buffer, 0))
        producer.update(silent.copy(generation = 4, audio = AudioConfig(12, 0, "EZA=")))
        val replacement = registry.open(producer.resource, 2)
        audio.close() // Late close must not clear/close the replacement queue.
        assertEquals(4, (replacement.read(buffer, 0) as SampleReadResult.FormatChanged).track.formatGeneration)
        producer.offerAudio(AudioRtp(1, 0, 12, byteArrayOf(1)), now)
        assertTrue(replacement.read(buffer, 0) is SampleReadResult.Sample)
        assertEquals(SampleReadResult.Timeout, video.read(buffer, 0))
        producer.close(); replacement.close(); video.close(); assertTrue(producer.retired.isCompleted)
    }
    @Test fun exclusiveLeasePreservesTooLargeSampleAndAnnouncesRecoveryEpoch() {
        val registry = XCastSamples()
        val producer = registry.create(config, {}, {})
        assertEquals(AudioBuffering.INTERACTIVE, producer.input.audioBuffering)
        val lease = registry.open(producer.resource, 1)
        assertTrue(runCatching { registry.open(producer.resource, 1) }.isFailure)
        val buffer = ByteBuffer.allocate(32)
        assertTrue(lease.read(buffer, 0) is SampleReadResult.FormatChanged)
        val now = System.nanoTime() / 1000
        producer.offer(VideoAccessUnit(byteArrayOf(0, 0, 0, 1, 0x65, 2), 90_000, true, now), now)
        assertEquals(SampleReadResult.BufferTooSmall(6), lease.read(ByteBuffer.allocate(2), 0))
        val first = lease.read(buffer, 0) as SampleReadResult.Sample
        assertEquals(1_000_000, first.info.presentationTimeUs)
        assertEquals(6, buffer.remaining())
        lease.reportPlayback(SamplePlaybackFeedback(first.info.streamEpoch, 1, true))
        producer.tick(now + 1)
        producer.loss(now + 2)
        producer.offer(VideoAccessUnit(byteArrayOf(0, 0, 0, 1, 0x65), 91_000, true, now + 3), now + 3)
        val changed = lease.read(buffer, 0) as SampleReadResult.FormatChanged
        assertEquals(2, changed.streamEpoch)
        assertEquals(2, (lease.read(buffer, 0) as SampleReadResult.Sample).info.streamEpoch)
        producer.close()
        assertEquals(SampleReadResult.Closed, lease.read(buffer, 0))
        assertTrue(runCatching { registry.open(producer.resource, 1) }.isFailure)
        assertFalse(producer.retired.isCompleted)
        lease.close(); lease.close()
        assertTrue(producer.retired.isCompleted)
    }
    @Test fun revokeWakesBlockedReader() {
        val registry = XCastSamples()
        val producer = registry.create(config, {}, {})
        val lease = registry.open(producer.resource, 1)
        lease.read(ByteBuffer.allocate(8), 0)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<SampleReadResult> { lease.read(ByteBuffer.allocate(8), 1000) }
            producer.close()
            assertEquals(SampleReadResult.Closed, result.get(200, TimeUnit.MILLISECONDS))
        } finally { lease.close(); executor.shutdownNow() }
    }
    @Test fun audioReadyAndRetirementIncludeBothIndependentConsumers() {
        val registry = XCastSamples()
        val producer = registry.create(config.copy(audio = AudioConfig(9, 0xfffffff0L, "EZA=")), {}, {})
        val video = registry.open(producer.resource, 1)
        assertFalse(producer.readable.isCompleted)
        val audio = registry.open(producer.resource, 2)
        assertTrue(producer.readable.isCompleted)
        assertTrue(runCatching { registry.open(producer.resource, 2) }.isFailure)
        val buffer = ByteBuffer.allocate(16)
        assertEquals(48_000, (audio.read(buffer, 0) as SampleReadResult.FormatChanged).track.sampleRate)
        val now = System.nanoTime() / 1000
        producer.offerAudio(AudioRtp(65535, 0x3f0, 9, byteArrayOf(1, 2, 3)), now)
        assertEquals(SampleReadResult.BufferTooSmall(3), audio.read(ByteBuffer.allocate(1), 0))
        assertEquals(21_333, (audio.read(buffer, 0) as SampleReadResult.Sample).info.presentationTimeUs)
        producer.close(); video.close()
        assertFalse(producer.retired.isCompleted)
        assertEquals(SampleReadResult.Closed, audio.read(buffer, 0))
        audio.close(); audio.close(); assertTrue(producer.retired.isCompleted)
    }
    @Test fun optionalAudioConsumerClosingDoesNotRevokeVideo() {
        val registry = XCastSamples()
        val producer = registry.create(config.copy(audio = AudioConfig(9, 0, "EZA=")), {}, {})
        val video = registry.open(producer.resource, 1)
        registry.open(producer.resource, 2).close()
        assertTrue(video.read(ByteBuffer.allocate(16), 0) is SampleReadResult.FormatChanged)
        val now = System.nanoTime() / 1000
        producer.offer(VideoAccessUnit(byteArrayOf(0, 0, 0, 1, 0x65), 0, true, now), now)
        assertTrue(video.read(ByteBuffer.allocate(16), 0) is SampleReadResult.Sample)
        producer.close(); video.close(); assertTrue(producer.retired.isCompleted)
    }
}
