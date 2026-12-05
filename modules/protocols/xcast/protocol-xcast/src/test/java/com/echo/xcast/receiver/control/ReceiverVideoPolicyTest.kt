package com.echo.xcast.receiver.control

import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers

import com.echo.xcast.api.ReceiverVideoQuality
import com.echo.xcast.api.ReceiverVideoPolicy
import com.echo.xcast.wire.*
import org.junit.Assert.*
import org.junit.Test

class ReceiverVideoPolicyTest {
    private val modes = VideoTierSpec.entries.flatMap { tier ->
        listOf(tier.width to tier.height, tier.height to tier.width).map { (w, h) ->
            VideoMode("hardware", w, h, tier.fps, 500_000, 16_000_000, level = VideoTiers.level(w, h, tier.fps))
        }
    }
    @Test fun defaultAndPersistedPreferenceStartsAt1080p60Or720p60InBothOrientations() {
        assertEquals(ReceiverVideoQuality.NORMAL, ReceiverVideoQuality.fromStored(null))
        assertEquals(ReceiverVideoQuality.NORMAL, ReceiverVideoQuality.fromStored("unknown"))
        val sender = MediaCapabilities(modes, aacLc = true, opus = true)
        for (quality in ReceiverVideoQuality.entries) for ((w, h) in listOf(1920 to 1080, 1080 to 1920)) {
            assertEquals(quality, ReceiverVideoQuality.fromStored(quality.name))
            val receiver = sender.limitedTo(quality)
            assertTrue(receiver.aacLc && receiver.opus)
            val selected = VideoTiers.ladder(sender, receiver, w, h, VideoPreference.DETAIL).first()
            assertEquals(if (quality == ReceiverVideoQuality.SMOOTH) VideoTierSpec.HD60 else VideoTierSpec.FHD60, selected.tier)
            assertEquals(60, selected.encoder.fps)
            assertEquals(ReceiverVideoPolicy(quality).height, minOf(selected.encoder.width, selected.encoder.height))
        }
    }
    @Test fun allQualitiesConstrainTheDetailSenderWithoutChangingItsPreference() {
        val sender = MediaCapabilities(modes)
        for (quality in ReceiverVideoQuality.entries) for (uhd in listOf(false, true)) {
            val receiver = sender.limitedTo(ReceiverVideoPolicy(quality, uhdEnabled = uhd))
            val expected = when {
                quality == ReceiverVideoQuality.SMOOTH -> VideoTierSpec.HD60
                quality == ReceiverVideoQuality.CLEAR && uhd -> VideoTierSpec.UHD60
                else -> VideoTierSpec.FHD60
            }
            for ((w, h) in listOf(3840 to 2160, 2160 to 3840)) {
                val ladder = VideoTiers.ladder(sender, receiver, w, h, VideoPreference.DETAIL)
                assertEquals(expected, ladder.first().tier)
                assertTrue(ladder.all { it.encoder.width <= w && it.encoder.height <= h })
            }
        }
        val qhd = sender.copy(video = modes.filter { maxOf(it.width, it.height) <= 2560 })
        assertEquals(VideoTierSpec.QHD60, VideoTiers.ladder(sender,
            qhd.limitedTo(ReceiverVideoPolicy(ReceiverVideoQuality.CLEAR, uhdEnabled = true)),
            3840, 2160, VideoPreference.DETAIL).first().tier)
    }
    @Test fun fallsBackToMeasuredHardwareWithoutInventing60fps() {
        val measured = MediaCapabilities(modes.filter { it.fps == 30 && maxOf(it.width, it.height) <= 1280 })
        val receiver = measured.limitedTo(ReceiverVideoQuality.CLEAR)
        assertEquals(VideoTierSpec.HD30, VideoTiers.ladder(MediaCapabilities(modes), receiver,
            1920, 1080, VideoPreference.DETAIL).first().tier)
    }
}
