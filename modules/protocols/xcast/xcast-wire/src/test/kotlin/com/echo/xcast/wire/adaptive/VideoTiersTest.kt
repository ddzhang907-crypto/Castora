package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.VideoMode
import com.echo.xcast.wire.XCastMessages
import com.echo.xcast.wire.obj

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class VideoTiersTest {
    private fun mode(w: Int, h: Int, fps: Int) = VideoMode("hardware", w, h, fps, 500_000, 16_000_000,
        level = VideoTiers.level(w, h, fps))
    private val media = MediaCapabilities(VideoTierSpec.entries.filter { it.width <= 1920 }.map { mode(it.width, it.height, it.fps) } +
        listOf(mode(960, 540, 30), mode(640, 360, 15)))
    private fun ladder(preference: VideoPreference = VideoPreference.DETAIL) = VideoTiers.ladder(media, media, 1920, 1080, preference)
    private fun load(tick: Int, rate: Int = 8_000_000): MediaLoad {
        val now = tick * 100_000L
        return MediaLoad(now, rate, 1_100_000, 60, 0, 0, 0.0, 0,
            networkCongested = false, decodedFrames = tick * 6L, playbackFresh = true, feedbackSerial = tick.toLong(),
            expectedPackets = tick * 30L, receivedPackets = tick * 30L, healthAvailable = true,
            jitterUs = 2_000, networkExcessUs = 2_000, rttUs = 10_000, minimumRttUs = 10_000,
            capacityBps = 5_000_000, capacityAtUs = now, playbackSerial = tick.toLong(), playbackWindowMs = 100)
    }

    @Test fun fourExactTiersKeepSpecifiedOrderAndUnsupportedModesAreSkipped() {
        val tiers = ladder()
        assertEquals(VideoTierSpec.entries.filter { it.width <= 1920 }, tiers.map { it.tier })
        assertEquals(listOf(8_000_000, 5_000_000, 4_000_000, 2_500_000), tiers.map { it.bitrate })
        assertEquals(VideoTierSpec.FHD30, ladder(VideoPreference.BALANCED).first().tier)
        assertEquals(VideoTierSpec.HD60, ladder(VideoPreference.SMOOTH).first().tier)
        val limited = media.copy(video = media.video.filter { it.fps == 30 })
        assertEquals(listOf(VideoTierSpec.FHD30, VideoTierSpec.HD30),
            VideoTiers.ladder(media, limited, 1920, 1080, VideoPreference.DETAIL).map { it.tier })
        assertEquals(VideoTierSpec.HD30, tiers.last().tier)
        assertTrue(VideoTiers.ladder(media, media, 1080, 1920).isEmpty())
    }

    @Test fun intermediateNetworkReportsDoNotInventDecoderStallsBetweenPlaybackSnapshots() {
        val control = AdaptiveVideoTier(ladder(), 0)
        for (tick in 0..300) {
            assertNull(control.observe(load(tick).copy(decodedFrames = tick / 6 * 30L,
                playbackSerial = (tick / 6).toLong(), playbackWindowMs = 500)))
        }
        assertFalse(control.ratePolicy.observing)
        for (tick in 301..400) assertNull(control.observe(load(tick, 500_000).copy(producedFrames = 10,
            encodedBitrate = 50_000, decodedFrames = 1500, playbackSerial = (tick / 6).toLong(), playbackWindowMs = 500)))
        assertEquals(0, control.index)
    }

    @Test fun freshPlaybackWindowsCanConfirmARealDecoderStall() {
        val control = AdaptiveVideoTier(ladder(), 0)
        var result: TierDecision? = null
        for (tick in 0..150) {
            val decision = control.observe(load(tick).copy(decodedFrames = 0,
                playbackSerial = (tick / 5).toLong(), playbackWindowMs = 500))
            if (decision != null) result = decision
        }
        assertEquals(1, result!!.index)
        assertTrue(result.reason.startsWith("playback_stalled"))
    }

    @Test fun portraitAndAligned720ModesPreserveAspectAndExplicitTierIdentity() {
        val portrait = MediaCapabilities(VideoTierSpec.entries.filter { it.width <= 1920 }.map { spec ->
            val (w, h) = spec.fit(1440, 3200)
            mode(w / 16 * 16, h / 16 * 16, spec.fps)
        })
        val tiers = VideoTiers.ladder(portrait, portrait, 1440, 3200, VideoPreference.DETAIL)
        assertEquals(4, tiers.size)
        assertEquals(3_200_000, VideoTiers.qualityFloor(tiers.first()))
        assertEquals(VideoTierSpec.HD30, tiers.last().tier)
        assertEquals(576, tiers.last().encoder.width)
        assertEquals(1280, tiers.last().encoder.height)
        val aligned = media.copy(video = media.video.map { if (it.width == 854) it.copy(width = 848) else it })
        assertEquals(1280, VideoTiers.ladder(aligned, aligned, 1920, 1080).last().encoder.width)
    }

    @Test fun asymmetricTvAlignmentKeeps720AsLowestAfterPhoneRotates() {
        // V2172A offers even sizes; V810 accepts 384x854 but rejects 854x384.
        val sender = MediaCapabilities(VideoTiers.captureSizes(1440, 3200, 2, 2).flatMap { (w, h) ->
            listOf(60, 30, 15).map { fps -> mode(w, h, fps) }
        }.take(64))
        val receiver = sender.copy(video = sender.video.filter { it.width % 16 == 0 })
        for ((w, h) in listOf(1440 to 3200, 3200 to 1440)) {
            val tiers = VideoTiers.ladder(sender, receiver, w, h, VideoPreference.SMOOTH)
            assertEquals(listOf(VideoTierSpec.HD60, VideoTierSpec.HD30), tiers.map { it.tier })
            assertEquals(if (w > h) 1280 to 576 else 576 to 1280, tiers.first().encoder.let { it.width to it.height })
            val sd = tiers.last().encoder
            assertEquals(if (w > h) 1280 to 576 else 576 to 1280, sd.width to sd.height)
        }
        val landscape = VideoTiers.ladder(sender, receiver, 3200, 1440, VideoPreference.SMOOTH)
        val control = AdaptiveVideoTier(landscape, 0, initial = VideoTierSpec.HD30)
        val changes = mutableListOf<VideoTierSpec>()
        for (tick in 0..100) control.observe(load(tick, 500_000))?.let { decision ->
            assertTrue(decision.reason.startsWith("quality_floor"))
            changes += requireNotNull(landscape[decision.index].tier)
            control.applied(decision, tick * 100_000L)
        }
        assertTrue(changes.isEmpty())
    }

    @Test fun peerAlignmentCandidatesKeepNativeDriverConstraintsAndHighResolutionChoices() {
        for ((aw, ah) in listOf(2 to 2, 8 to 2, 16 to 16, 32 to 8)) {
            val sizes = VideoTiers.captureSizes(1440, 3200, aw, ah)
            assertTrue(sizes.all { (w, h) -> w % aw == 0 && h % ah == 0 })
            assertTrue(864 to 1920 in sizes)
            assertTrue(1920 to 864 in sizes)
            assertTrue(576 to 1280 in sizes)
            assertTrue(1280 to 576 in sizes)
        }
    }

    @Test fun macroblockRateAndLegacyHelloRemainCompatible() {
        assertEquals(31, VideoTiers.level(1280, 720, 30)); assertEquals(32, VideoTiers.level(1280, 720, 60))
        assertEquals(40, VideoTiers.level(1920, 1080, 30)); assertEquals(42, VideoTiers.level(1920, 1080, 60))
        val hello = XCastMessages.hello(1, "phone", "Phone", media, true, true, true)
        assertTrue(MediaCapabilities.parse(hello.body.obj("media")).video.all(VideoTiers::legacy))
        assertEquals(media, MediaCapabilities.parse(hello.body.obj("realtimeMedia")))
    }

    @Test fun persistentPlaybackDeficitAtSixPointEightDropsAfterTenSecondsAndOnlyCommitsOnReady() {
        val control = AdaptiveVideoTier(ladder(), 0)
        var decision: TierDecision? = null
        for (tick in 0..140) {
            val value = load(tick, 6_800_000).copy(rateReducedAtUs = if (tick >= 40) 4_000_000 else Long.MIN_VALUE,
                expiredFrames = (tick / 5).toLong(), decodedFrames = tick.toLong())
            decision = control.observe(value)
            if (decision != null) { assertTrue(tick >= 130); break }
        }
        assertEquals(1, decision!!.index)
        assertEquals(5_000_000, decision.bitrate)
        assertTrue(decision.reason.startsWith("continuity_after_rate_cut"))
        assertEquals(0, control.index)
        assertNull(control.observe(load(141).copy(expiredFrames = 30)))
        control.applied(decision, 14_100_000)
        assertEquals(1, control.index)
        assertNull(control.observationStartedUs)
        for (tick in 142..180) assertNull(control.observe(load(tick, 5_000_000).copy(expiredFrames = 30)))
    }

    @Test fun laterRateChangesSettlingAndAudioGenerationDoNotRestartObservation() {
        val control = AdaptiveVideoTier(ladder(), 0)
        var decision: TierDecision? = null
        for (tick in 0..140) {
            val cut = when { tick >= 90 -> 9_000_000L; tick >= 60 -> 6_000_000L; tick >= 40 -> 4_000_000L; else -> Long.MIN_VALUE }
            decision = control.observe(load(tick, 6_000_000).copy(rateReducedAtUs = cut,
                rateSettling = tick in 60..70, expiredFrames = (tick / 5).toLong(), decodedFrames = tick.toLong()))
            if (tick in 40..130) assertTrue(requireNotNull(control.observationStartedUs) <= 4_000_000L)
            if (decision != null) break
        }
        assertEquals(1, decision!!.index)
    }

    @Test fun recoveredEventsDoNotCutRateOrChangeSpecificationEvenWhenThreeOccurInOneSecond() {
        val control = AdaptiveVideoTier(ladder(), 0)
        for (tick in 0..200) {
            val events = when { tick >= 54 -> 3L; tick >= 52 -> 2L; tick >= 50 -> 1L; else -> 0L }
            assertNull(control.observe(load(tick).copy(admissionRejects = events, chainRecoveries = events)))
        }
        assertFalse(control.ratePolicy.observing)
        assertEquals(Long.MIN_VALUE, control.ratePolicy.reductionId)
        assertEquals(0, control.index)
    }

    @Test fun isolatedPressureInTwoSecondsDoesNotBecomeTenSecondsOfPersistentFailure() {
        val control = AdaptiveVideoTier(ladder(), 0)
        for (tick in 0..200) assertNull(control.observe(load(tick, 6_800_000).copy(
            rateReducedAtUs = if (tick >= 40) 4_000_000 else Long.MIN_VALUE,
            decodeQueueUs = if (tick in 60..69 || tick in 120..129) 180_000 else 0)))
        assertEquals(0, control.index)
    }

    @Test fun persistentPacketLossStillFallsBackAfterObservation() {
        val control = AdaptiveVideoTier(ladder(), 0)
        var decision: TierDecision? = null
        for (tick in 0..200) {
            decision = control.observe(load(tick, 6_800_000).copy(receivedPackets = tick * 27L,
                networkCongested = true, networkHealthy = false,
                rateReducedAtUs = if (tick >= 40) 4_000_000 else Long.MIN_VALUE))
            if (decision != null) break
        }
        assertEquals(1, decision!!.index)
        assertTrue(decision.reason.startsWith("continuity_after_rate_cut"))
    }

    @Test fun timelyReorderOneBurstStaticAndUnknownFeedbackDoNotCauseDownshift() {
        val control = AdaptiveVideoTier(ladder(), 0)
        for (tick in 0..200) {
            val withheld = if (tick in 20..21) 10 else 0
            assertNull(control.observe(load(tick).copy(receivedPackets = tick * 30L - withheld,
                expiredFrames = if (tick >= 50) 1 else 0, jitterUs = 120_000)))
        }
        assertFalse(control.ratePolicy.observing)
        for (tick in 201..400) assertNull(control.observe(load(tick, 500_000).copy(producedFrames = 1, expiredFrames = 1)))
        for (tick in 401..600) assertNull(control.observe(load(tick, 500_000).copy(feedbackAgeUs = 600_000)))
        assertEquals(0, control.index)
    }

    @Test fun stallAndQualityFloorBothWaitTenSecondsAndAdvanceOnlyOneTier() {
        val control = AdaptiveVideoTier(ladder(), 0)
        var decision: TierDecision? = null
        var firstTick = 0
        for (tick in 0..200) {
            decision = control.observe(load(tick).copy(decodedFrames = 0))
            if (tick < 130) assertNull(decision)
            if (decision != null) { firstTick = tick; break }
        }
        assertEquals(1, decision!!.index)
        assertTrue(decision.reason.startsWith("playback_stalled"))
        assertNull(control.observe(load(firstTick + 1, 500_000)))
        control.applied(decision, (firstTick + 1) * 100_000L)
        var next: TierDecision? = null
        for (tick in firstTick + 2..firstTick + 200) {
            next = control.observe(load(tick, 500_000).copy(decodeQueueUs = 250_000))
            if (tick < firstTick + 130) assertNull(next)
            if (next != null) break
        }
        assertEquals(2, next!!.index)
        assertTrue(next.reason.startsWith("quality_floor"))
    }

    @Test fun lowest720TierAdjustsRateWithoutRebuildingOrGoingBelowThirtyFps() {
        val control = AdaptiveVideoTier(ladder(), 0, initial = VideoTierSpec.HD30)
        var firstRequest = Long.MIN_VALUE
        for (tick in 0..400) {
            assertNull(control.observe(load(tick, 500_000).copy(expiredFrames = (tick / 5).toLong(), decodedFrames = tick.toLong())))
            if (firstRequest == Long.MIN_VALUE && control.ratePolicy.reductionId != Long.MIN_VALUE) firstRequest = control.ratePolicy.reductionId
        }
        assertEquals(3, control.index)
        assertTrue(control.ratePolicy.reductionId > firstRequest)
    }

    @Test fun upgradeNeedsSixtyHealthySecondsFreshCapacityAndIsSpentAcrossOrientation() {
        val session = TierSession()
        val control = AdaptiveVideoTier(ladder(), 0, session)
        var down: TierDecision? = null
        var tick = 0
        while (down == null && tick < 200) down = control.observe(load(tick++, 3_000_000).copy(decodeQueueUs = 250_000))
        assertNotNull(down)
        control.applied(down!!, tick * 100_000L)
        val appliedTick = tick
        for (i in tick..(appliedTick + 700)) assertNull(control.observe(load(i, 5_000_000).copy(capacityBps = 20_000_000, capacityAtUs = 0)))
        var up: TierDecision? = null
        tick = appliedTick + 701
        while (up == null && tick < appliedTick + 850) up = control.observe(load(tick++, 5_000_000).copy(capacityBps = 20_000_000))
        assertNotNull(up)
        assertEquals(0, up!!.index)
        assertTrue(session.upgradeUsed)
        control.applied(up, tick * 100_000L)
        var rollback: TierDecision? = null
        val trialTick = tick
        while (rollback == null && tick < trialTick + 50) {
            rollback = control.observe(load(tick).copy(decodeQueueUs = 250_000))
            tick++
        }
        assertNotNull(rollback)
        assertEquals(1, rollback!!.index)
        assertTrue(rollback.reason.startsWith("upgrade_rollback"))
        control.applied(rollback, tick * 100_000L)
        val rotated = AdaptiveVideoTier(ladder(), tick * 100_000L, session, VideoTierSpec.FHD30)
        for (i in tick..tick + 900) assertNull(rotated.observe(load(i, 5_000_000).copy(capacityBps = 20_000_000)))
        assertEquals(1, rotated.index)
    }
}
