package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers

import org.junit.Assert.*
import org.junit.Test

class ExtendedVideoTiersTest {
    private fun caps(w: Int, h: Int, mime: String) = MediaCapabilities(
        VideoTiers.captureSizes(w, h, 2, 2).flatMap { (x, y) -> listOf(60, 30).map { fps ->
            VideoMode("hardware", x, y, fps, 500_000, 64_000_000,
                profile = if (mime == "video/hevc") 1 else 66,
                level = VideoTiers.level(x, y, fps, mime), mime = mime)
        } })

    @Test fun orderedEightTierLadderHasCodecSpecificQhdRatesAndFloors() {
        for (mime in listOf("video/avc", "video/hevc")) {
            val caps = caps(3840, 2160, mime)
            val ladder = VideoTiers.ladder(caps, caps, 3840, 2160, VideoPreference.DETAIL)
            assertEquals(listOf(VideoTierSpec.UHD60, VideoTierSpec.UHD30, VideoTierSpec.QHD60, VideoTierSpec.QHD30,
                VideoTierSpec.FHD60, VideoTierSpec.FHD30, VideoTierSpec.HD60, VideoTierSpec.HD30), ladder.map { it.tier })
            val hevc = mime == "video/hevc"
            assertEquals(if (hevc) listOf(20_000_000, 12_000_000, 10_000_000, 6_000_000, 8_000_000, 5_000_000, 4_000_000, 2_500_000)
                else listOf(32_000_000, 20_000_000, 14_000_000, 8_000_000, 8_000_000, 5_000_000, 4_000_000, 2_500_000),
                ladder.map { it.bitrate })
            assertEquals(if (hevc) listOf(10_000_000, 6_000_000, 5_000_000, 3_000_000, 4_000_000, 2_500_000, 2_500_000, 1_200_000)
                else listOf(16_000_000, 10_000_000, 7_000_000, 4_000_000, 4_000_000, 2_500_000, 2_500_000, 1_200_000),
                ladder.map(VideoTiers::qualityFloor))
            assertEquals(VideoTierSpec.FHD30, VideoTiers.ladder(caps, caps, 3840, 2160, VideoPreference.BALANCED).first().tier)
            assertEquals(VideoTierSpec.HD60, VideoTiers.ladder(caps, caps, 3840, 2160, VideoPreference.SMOOTH).first().tier)
        }
    }

    @Test fun qhdSourceKeepsItsTierWithoutUpscalingInEitherOrientation() {
        for ((w, h) in listOf(2560 to 1440, 1440 to 2560, 2560 to 1600, 1600 to 2560)) {
            val caps = caps(w, h, "video/avc")
            val ladder = VideoTiers.ladder(caps, caps, w, h, VideoPreference.DETAIL)
            assertTrue(ladder.all { it.encoder.width <= w && it.encoder.height <= h })
            assertTrue(ladder.all { kotlin.math.abs(it.encoder.width.toDouble() / it.encoder.height - w.toDouble() / h) < .015 })
            if (minOf(w, h) == 1440) assertEquals(VideoTierSpec.QHD60, ladder.first().tier)
            val qhd = ladder.first { it.tier == VideoTierSpec.QHD60 }
            val expected = 7_000_000L * qhd.encoder.width * qhd.encoder.height / (2560 * 1440)
            assertEquals(expected.toInt(), VideoTiers.qualityFloor(qhd))
            assertEquals(6_000_000, VideoTiers.qualityFloor(qhd.copy(
                encoder = qhd.encoder.copy(maxBitrate = 6_000_000))))
        }
    }

    @Test fun unavailableQhdIsSkipped() {
        val sender = caps(3840, 2160, "video/avc")
        val receiver = sender.copy(video = sender.video.filter { maxOf(it.width, it.height) != 2560 })
        val ladder = VideoTiers.ladder(sender, receiver, 3840, 2160, VideoPreference.DETAIL)
        assertEquals(listOf(VideoTierSpec.UHD60, VideoTierSpec.UHD30, VideoTierSpec.FHD60, VideoTierSpec.FHD30,
            VideoTierSpec.HD60, VideoTierSpec.HD30), ladder.map { it.tier })
    }
}
