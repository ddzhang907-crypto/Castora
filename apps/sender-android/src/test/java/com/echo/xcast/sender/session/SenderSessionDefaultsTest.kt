package com.echo.xcast.sender.session

import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers
import org.junit.Assert.*
import org.junit.Test

class SenderSessionDefaultsTest {
    private fun mode(width: Int, height: Int, fps: Int) = VideoMode(
        "hardware", width, height, fps, 500_000, 16_000_000,
        level = VideoTiers.level(width, height, fps)
    )

    private val capabilities = MediaCapabilities(VideoTierSpec.entries.filter { it.width <= 1920 }.map {
        mode(it.width, it.height, it.fps)
    })

    @Test fun newCastStartsAtFullHd60AndRetainsTheEntireFallbackLadder() {
        val ladder = VideoTiers.ladder(capabilities, capabilities, 1920, 1080, SenderSessionDefaults.videoPreference)
        val first = ladder.first()
        assertEquals(1920, first.encoder.width)
        assertEquals(1080, first.encoder.height)
        assertEquals(60, first.encoder.fps)
        assertEquals(8_000_000, first.bitrate)
        assertEquals(VideoTierSpec.entries.filter { it.width <= 1920 }, ladder.map { it.tier })
    }

    @Test fun receiverWithout60FpsStillNegotiatesTheBestSupportedMode() {
        val receiver = capabilities.copy(video = capabilities.video.filter { it.fps == 30 })
        val ladder = VideoTiers.ladder(capabilities, receiver, 1920, 1080, SenderSessionDefaults.videoPreference)
        assertEquals(listOf(VideoTierSpec.FHD30, VideoTierSpec.HD30), ladder.map { it.tier })
        assertEquals(5_000_000, ladder.first().bitrate)
    }

    @Test fun portraitPhonePreservesAspectRatioInsteadOfStretchingTo1080By1920() {
        val portrait = MediaCapabilities(VideoTierSpec.entries.filter { it.width <= 1920 }.map {
            val (width, height) = it.fit(1440, 3200)
            mode(width / 16 * 16, height / 16 * 16, it.fps)
        })
        val first = VideoTiers.ladder(portrait, portrait, 1440, 3200, SenderSessionDefaults.videoPreference).first()
        assertEquals(VideoTierSpec.FHD60, first.tier)
        assertEquals(864, first.encoder.width)
        assertEquals(1920, first.encoder.height)
        assertEquals(60, first.encoder.fps)
    }
}
