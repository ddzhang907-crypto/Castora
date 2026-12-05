package com.echo.xcast.realtime.audio

import com.echo.xcast.realtime.RealtimePlaybackFactory

import com.echo.xcast.api.*
import org.junit.Assert.*
import org.junit.Test

class RealtimeAudioPolicyTest {
    private fun track(vararg csd: Int) = MediaTrack("audio/mp4a-latm", 44100, sampleRate = 44100,
        channels = 2, bitDepth = 16, codecSpecificData = listOf(CodecConfig(csd.map { it.toByte() }.toByteArray())))

    @Test fun aacLcAndExtendedObjectTypeEldUseTheirRealCsd() {
        assertEquals(2, RealtimeAudioPolicy.profile(track(0x12, 0x10)))
        assertEquals(39, RealtimeAudioPolicy.profile(track(0xf8, 0xe8, 0x50, 0)))
        assertThrows(IllegalArgumentException::class.java) { RealtimeAudioPolicy.profile(track(0x12, 0x10).copy(sampleRate = 48000)) }
        assertThrows(IllegalArgumentException::class.java) { RealtimeAudioPolicy.profile(track(0x2a, 0x10)) }
    }
    @Test fun queueAgeUsesArrivalNotProtocolPresentationTime() {
        assertFalse(RealtimeAudioPolicy.stale(1_000_000, 1_120_000))
        assertFalse(RealtimeAudioPolicy.stale(1_000_000, 1_500_000))
        assertTrue(RealtimeAudioPolicy.stale(1_000_000, 1_500_001))
    }
    @Test fun networkPauseAndDecoderLookaheadDoNotTriggerStallRecovery() {
        assertFalse(RealtimeAudioPolicy.decoderStalled(1, 1_000_000, 1_300_000, 40_000))
        assertFalse(RealtimeAudioPolicy.decoderStalled(3, 1_000_000, 1_300_000, 40_000))
        assertFalse(RealtimeAudioPolicy.decoderStalled(4, 1_280_000, 1_300_000, 40_000))
        assertFalse(RealtimeAudioPolicy.decoderStalled(4, 1_000_000, 1_040_000, 40_000))
        assertTrue(RealtimeAudioPolicy.decoderStalled(4, 1_000_000, 1_040_001, 40_000))
        assertFalse(RealtimeAudioPolicy.decoderStalled(4, null, 1_300_000, 40_000))
    }
    @Test fun miracastAudioAccepts48kHzAndPcmButRejectsMismatchedConfiguration() {
        assertEquals(2, RealtimeAudioPolicy.profile(track(0x11, 0x90).copy(sampleRate = 48000, clockRate = 48000)))
        assertTrue(RealtimeAudioPolicy.supported(MediaTrack("audio/raw", 48000,
            sampleRate = 48000, channels = 2, bitDepth = 16)))
        assertFalse(RealtimeAudioPolicy.supported(MediaTrack("audio/raw", 48000,
            sampleRate = 48000, channels = 1, bitDepth = 16)))
    }
    @Test fun immediateMirrorAcceptsAudioBeforeOrAfterVideoWithoutTimeline() {
        val video = MediaTrack("video/avc", 90000, 110, width = 640, height = 360,
            codecSpecificData = listOf(CodecConfig(byteArrayOf(7)), CodecConfig(byteArrayOf(8))))
        val factory = RealtimePlaybackFactory(SampleStreamResolver.NONE)
        val stream = MediaInput.SampleStream(MediaResourceId("mirror"), listOf(video), SampleDelivery.IMMEDIATE)
        val media = MediaItem(stream, "Mirror", kind = MediaKind.MIRROR)
        assertEquals(RenderCapabilities.LIVE.copy(mirrorSync = true), factory.capabilities(media))
        assertEquals(RenderCapabilities.LIVE.copy(mirrorSync = true), factory.capabilities(media.copy(input = stream.copy(tracks = listOf(track(0x12, 0x10), video)))))
    }
}
