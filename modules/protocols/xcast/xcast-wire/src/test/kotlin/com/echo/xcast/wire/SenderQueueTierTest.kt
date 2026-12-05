package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.AdaptiveVideoTier
import com.echo.xcast.wire.adaptive.MediaLoad
import com.echo.xcast.wire.adaptive.TierDecision
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers

import org.junit.Assert.*
import org.junit.Test

class SenderQueueTierTest {
    private val media = MediaCapabilities(VideoTierSpec.entries.map {
        VideoMode("hardware", it.width, it.height, it.fps, 500_000, 16_000_000,
            level = VideoTiers.level(it.width, it.height, it.fps))
    })
    private val tiers = VideoTiers.ladder(media, media, 1920, 1080, VideoPreference.DETAIL)

    private fun load(tick: Int, queueUs: Long = 900_000, rate: Int = 6_800_000) =
        MediaLoad(tick * 100_000L, rate, 8_000_000, 60, queueUs, 0, 0.0, 0,
            networkCongested = false, networkHealthy = false, decodedFrames = tick / 5 * 25L,
            playbackFresh = true, feedbackSerial = (tick / 2).toLong(),
            expectedPackets = tick / 2 * 60L, receivedPackets = tick / 2 * 60L,
            playbackSerial = (tick / 5).toLong(), playbackWindowMs = 500)

    @Test fun sustainedLatencyDropsOneTierAfterRecoveryObservationEvenWithNoPacketLoss() {
        val control = AdaptiveVideoTier(tiers, 0)
        for (tick in 0 until 130) assertNull("tick=$tick", control.observe(load(tick)))
        val decision = requireNotNull(control.observe(load(130)))
        assertEquals(VideoTierSpec.FHD30, tiers[decision.index].tier)
        assertEquals(5_000_000, decision.bitrate)
        assertTrue(decision.reason.startsWith("sender_queue_persistent"))
        assertTrue(decision.reason.contains("senderWatchMs=10000"))
        assertEquals(0, control.index) // Only READY commits a requested tier.
    }

    @Test fun isolatedPeaksAndSixSecondBurstsCanRecoverWithoutDownshift() {
        val control = AdaptiveVideoTier(tiers, 0)
        for (tick in 0..300) {
            val queue = if (tick in 30..89 || tick in 140..199) 1_800_000L else 0L
            assertNull("tick=$tick", control.observe(load(tick, queue)))
        }
        assertEquals(0, control.index)
    }

    @Test fun aLargeQueueThatIsClearlyDrainingIsAllowedToRecoverPastTenSeconds() {
        val control = AdaptiveVideoTier(tiers, 0)
        for (tick in 0..220) {
            val queue = if (tick < 100) 1_800_000L else (1_800_000L - (tick - 100) * 20_000).coerceAtLeast(0)
            assertNull("tick=$tick queue=$queue", control.observe(load(tick, queue)))
        }
        assertEquals(0, control.index)
    }

    @Test fun briefDipAndOrdinaryRateChangesDoNotErasePersistentLatency() {
        val control = AdaptiveVideoTier(tiers, 0)
        var decision: TierDecision? = null
        for (tick in 0..130) {
            val rate = if (tick >= 80) 5_780_000 else 6_800_000
            decision = control.observe(load(tick, if (tick == 70) 0 else 900_000, rate).copy(
                rateReducedAtUs = if (tick >= 80) 8_000_000 else 4_000_000,
                rateSettling = tick in 80..94))
            if (tick < 130) assertNull("tick=$tick", decision)
        }
        assertTrue(requireNotNull(decision).reason.startsWith("sender_queue_persistent"))
    }

    @Test fun unknownFeedbackStaticContentAndStartupCannotTriggerTheNewFallback() {
        for (kind in 0..3) {
            val control = AdaptiveVideoTier(tiers, 0)
            for (tick in 0..200) {
                val value = load(tick, 1_900_000)
                val ignored = when (kind) {
                    0 -> value.copy(feedbackAgeUs = 600_000)
                    1 -> value.copy(producedFrames = 1, encodedBitrate = 50_000)
                    2 -> value.copy(startup = true)
                    else -> value.copy(adaptationReady = false)
                }
                assertNull("kind=$kind tick=$tick", control.observe(ignored))
            }
        }
    }

    @Test fun longFeedbackGapStartsAFreshObservationInsteadOfUsingOldPressure() {
        val control = AdaptiveVideoTier(tiers, 0)
        for (tick in 0..89) assertNull(control.observe(load(tick)))
        for (tick in 90..109) assertNull(control.observe(load(tick).copy(feedbackAgeUs = 1_500_000)))
        for (tick in 110..209) assertNull("tick=$tick", control.observe(load(tick)))
        assertNotNull(control.observe(load(210)))
    }

    @Test fun pendingChangeAndNewTierWarmupPreventRepeatedImmediateDownshifts() {
        val control = AdaptiveVideoTier(tiers, 0)
        var first: TierDecision? = null
        for (tick in 0..130) control.observe(load(tick))?.let { first = it }
        for (tick in 131..139) assertNull(control.observe(load(tick)))
        control.applied(requireNotNull(first), 14_000_000)
        assertEquals(1, control.index)
        for (tick in 140 until 270) assertNull("tick=$tick", control.observe(load(tick, rate = 5_000_000)))
        assertEquals(2, requireNotNull(control.observe(load(270, rate = 5_000_000))).index)
    }

    @Test fun lowestTierDoesNotRebuildOrIssueRepeatedTierRequestsForBacklog() {
        val control = AdaptiveVideoTier(tiers, 0, initial = VideoTierSpec.HD30)
        for (tick in 0..300) assertNull(control.observe(load(tick, rate = 1_000_000)))
        assertEquals(tiers.lastIndex, control.index)
        assertNull(control.pending)
    }
}
