package com.echo.xcast.realtime.video

import com.echo.xcast.api.*
import org.junit.Assert.*
import org.junit.Test

class VideoContinuityTest {
    private val track = MediaTrack("video/avc", 90000, width = 1920, height = 1080,
        codecSpecificData = listOf(CodecConfig(byteArrayOf(7)), CodecConfig(byteArrayOf(8))))
    private fun sample(epoch: Long = 1, generation: Long = 1, key: Boolean = false, discontinuity: Boolean = false) =
        SampleInfo(1, epoch, generation, 1, 1_000_000, null, key, discontinuity, 8)

    @Test fun freshDecoderAndSurfaceRecreationWaitForKeyFrame() {
        val gate = VideoContinuity().apply { format(track, 1) }
        assertFalse(gate.accept(sample()))
        assertTrue(gate.accept(sample(key = true)))
        assertTrue(gate.accept(sample()))
        gate.reset()
        assertFalse(gate.accept(sample()))
        assertTrue(gate.accept(sample(key = true)))
    }
    @Test fun epochFormatAndTrackMustMatchBeforeKeyFrameCanOpenGate() {
        val gate = VideoContinuity().apply { format(track.copy(formatGeneration = 2), 3) }
        assertFalse(gate.accept(sample(key = true)))
        assertFalse(gate.accept(sample(epoch = 3, generation = 1, key = true)))
        assertFalse(gate.accept(sample(epoch = 3, generation = 2, key = true).copy(trackId = 9)))
        assertFalse(gate.accept(sample(epoch = 3, generation = 2)))
        assertTrue(gate.accept(sample(epoch = 3, generation = 2, key = true)))
    }
    @Test fun discontinuityBreaksDependencyChain() {
        val gate = VideoContinuity().apply { format(track, 1) }
        assertTrue(gate.accept(sample(key = true)))
        assertFalse(gate.accept(sample(discontinuity = true)))
        assertFalse(gate.accept(sample()))
        assertTrue(gate.accept(sample(key = true, discontinuity = true)))
    }
    @Test fun formatsStayWithinUhdContract() {
        assertTrue(VideoContinuity.isSupported(track))
        assertTrue(VideoContinuity.isSupported(track.copy(width = 1080, height = 1920)))
        assertFalse(VideoContinuity.isSupported(track.copy(width = 4096, height = 2160)))
        assertFalse(VideoContinuity.isSupported(track.copy(codecSpecificData = emptyList())))
        assertFalse(VideoContinuity.isSupported(track.copy(mimeType = "video/hevc")))
    }
    @Test fun outputScheduleWaitsForMappedPtsAndDropsLateFrames() {
        assertEquals(VideoSchedule.Decision.WAIT, VideoSchedule.decide(1_100_000, 1_000_000))
        assertEquals(VideoSchedule.Decision.RENDER, VideoSchedule.decide(1_000_000, 1_010_000))
        assertEquals(VideoSchedule.Decision.DROP, VideoSchedule.decide(1_000_000, 1_300_000))
    }
    @Test(expected = IllegalArgumentException::class) fun invalidClockCannotHoldDecoderIndefinitely() {
        VideoSchedule.decide(10_000_000, 1_000_000)
    }
}
