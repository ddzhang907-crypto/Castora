package com.echo.xcast.wire

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MediaNegotiationTest {
    private val mode = VideoMode("hardware", 1280, 720, 30, 500_000, 6_000_000)
    // Baseline SPS: profile_idc=66, level_idc=31, 80x45 macroblocks, progressive, no crop.
    private val config = MediaConfig(1, 41000,
        VideoConfig(1280, 720, 30, 3_000_000, 0xffff_ffff, 0xffff_ffff, "Z0IAH/QCgC3I", "aM48gA=="))

    @Test fun fullHdCroppedSpsRequiresExplicitExtendedConfigAndMatchingLevel() {
        // Baseline level 4, 120x68 macroblocks, bottom crop of four 4:2:0 units (1088 -> 1080).
        val full = config.copy(video = config.video.copy(width = 1920, height = 1080, level = 40,
            sps = "Z0IAKPQDwBE/Kg=="), performanceTiers = true)
        assertEquals(full, MediaConfig.parse(full.json()))
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(full.copy(performanceTiers = false).json()) }
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(full.copy(video = full.video.copy(level = 31)).json()) }
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(full.copy(video = full.video.copy(height = 1072)).json()) }
        val fast = config.copy(video = config.video.copy(fps = 60, level = 32, sps = "Z0IAIPQCgC3I"), performanceTiers = true)
        assertEquals(fast, MediaConfig.parse(fast.json()))
    }

    @Test fun intersectsExactModesAndBitrateRangesWithoutCombiningDifferentCodecs() {
        val sender = MediaCapabilities(listOf(mode, mode.copy(codec = "small", width = 640, height = 360)), true)
        val receiver = MediaCapabilities(listOf(mode.copy(codec = "decoder", maxBitrate = 2_000_000)), false)
        val selected = requireNotNull(MediaNegotiation.select(sender, receiver, false, true))
        assertEquals(2_000_000, selected.bitrate)
        assertFalse(selected.audio)
        assertNull(MediaNegotiation.select(sender, receiver, true))
        assertNull(MediaNegotiation.select(MediaCapabilities(listOf(mode.copy(minBitrate = 4_000_000))), receiver, false))
        assertNull(MediaNegotiation.select(sender, MediaCapabilities(listOf(mode.copy(fps = 15))), false))
        assertNull(MediaNegotiation.select(MediaCapabilities(), receiver, false))
        assertEquals(receiver, MediaCapabilities.parse(receiver.json()))
    }

    @Test fun fixedConfigAndOptionalAacRoundTripAndReadyEchoIsExact() {
        assertEquals(config, MediaConfig.parse(config.json()))
        val audio = config.copy(audio = AudioConfig(2, 0, "EZA="))
        assertEquals(audio, MediaConfig.parse(audio.json()))
        val ready = MediaReady(audio, 42000, 3)
        assertEquals(ready, MediaReady.parse(ready.json(), audio))
        assertThrows(IllegalArgumentException::class.java) { MediaReady.parse(ready.json(), audio.copy(generation = 2)) }
        assertThrows(IllegalArgumentException::class.java) { MediaReady.parse(ready.copy(feedbackSsrc = 2).json(), audio) }
    }

    @Test fun rejectsWrongCsdDimensionsProfilesAndMalformedTrackNumbers() {
        for (video in listOf(config.video.copy(width = 640), config.video.copy(profile = 100),
            config.video.copy(sps = "AAABZ0IAH/QCgC3I"), config.video.copy(sps = "Z0IAHw=="),
            config.video.copy(pps = "Z0IAH/QCgC3I"), config.video.copy(sps = "!!!"),
            config.video.copy(ssrc = 0), config.video.copy(rtpTimestampBase = 0x1_0000_0000))) {
            assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(config.copy(video = video).json()) }
        }
        val badAudio = config.copy(audio = AudioConfig(2, 0, "EhA=")) // 44.1kHz is not negotiated
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(badAudio.json()) }
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(config.json().with("udpPort", JsonPrimitive("41000"))) }
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(config.json().with("generation", JsonPrimitive(1.5))) }
        assertEquals(config, MediaConfig.parse(config.json().with("futureOptional", JsonPrimitive(true))))
    }

    @Test fun capabilityFlagsRemainSeparateFromCodecCandidates() {
        val body = buildJsonObject {
            put("deviceId", "tv"); put("name", "TV"); put("role", "receiver")
            put("features", JsonArray(listOf(JsonPrimitive("discovery"), JsonPrimitive("negotiation"))))
            put("media", MediaCapabilities(listOf(mode), true).json()); put("busy", false)
            put("videoMirror", false); put("playbackAudio", false)
        }
        val hello = XCastMessages.receiver(ControlMessage("CAPS", 1, "session", body), 1)
        assertTrue(requireNotNull(hello.media).aacLc)
        assertFalse(hello.videoMirror)
        assertFalse(hello.playbackAudio)
    }

    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(toMutableMap().apply { put(key, value) })
}
