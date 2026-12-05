package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.CongestionBlock
import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.ReceivePressure
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.SenderClock

import org.junit.Assert.*
import org.junit.Test

class RealtimeRateControllerTest {
    @Test fun diagnosticReadsDoNotStartProbesOrChangeRateDecisions() {
        val observed = controller()
        val baseline = controller()
        for (ms in 100L..5000L step 100) {
            repeat(3) { observed.feedbackDiagnostic(ms * 1000) }
            val ingress = ReceivePressure(1000, 1000, 0, true)
            assertEquals(step(baseline, ms, actual = 10_000_000, ingress = ingress),
                step(observed, ms, actual = 10_000_000, ingress = ingress))
            val before = observed.feedbackDiagnostic(ms * 1000)
            assertEquals(before, observed.feedbackDiagnostic(ms * 1000))
            assertEquals(baseline.pacingBudget(ms * 1000, true), observed.pacingBudget(ms * 1000, true))
            assertEquals(baseline.bitrate, observed.bitrate)
            assertEquals(baseline.networkBudget, observed.networkBudget)
        }
        assertTrue(observed.feedbackDiagnostic(5_000_000).contains("kernelTimestamps=true"))
        assertTrue(observed.feedbackDiagnostic(5_000_000).contains("probeCooldownUs="))
    }

    @Test fun persistentCleanIngressRttAndForwardDeficitProtectLoadDuringContinuityObservation() {
        val c = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0, adaptiveTransport = true)
        var sequence = 0L
        fun report(ms: Long, rtt: Long): RateDecision? {
            val now = ms * 1000
            assertTrue(c.feedback(NetworkFeedback(1, ++sequence, 200, 100, 100, 100_000,
                ingress = ReceivePressure(1000, 1000, 0, true)), now, rtt))
            if (ms >= 2200) c.timing(PacketTiming(0.0, 120_000, 4_000_000, 40,
                now - 500_000, now - 1000, windowUs = 500_000, sentBps = 10_000_000), now)
            return c.tick(now, 0, 60, c.bitrate.toLong())
        }
        for (ms in 100L..2000L step 100) assertNull(report(ms, 8000))
        c.tierPolicy(TierRatePolicy(observing = true, ceiling = 8_000_000))
        var at = 0L
        for (ms in 2200L..10000L step 200) {
            val cut = report(ms, 250_000) ?: continue
            assertEquals("persistent_network_rtt", cut.reason)
            assertEquals(7_200_000, cut.bitrate)
            assertTrue(ms >= 7000)
            at = ms; break
        }
        assertTrue(at > 0)
        assertTrue(c.networkCongested)
        for (ms in at + 100..at + 900 step 100) assertNull(c.tick(ms * 1000, 0, 60, c.bitrate.toLong()))
    }

    @Test fun rttProtectionRejectsShortSpikesMissingIngressReceiverWorkAndDuplicateReports() {
        for (scenario in 0..7) {
            val c = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0, adaptiveTransport = true)
            for (i in 1L..70L) {
                val now = i * 100_000
                val high = if (scenario == 0) i in 30L..33L else i > 20
                val queue = if (scenario == 2 && i > 20) 1_000_000 - i * 10_000 else 1000
                c.feedback(NetworkFeedback(if (scenario == 6 && i > 21) 2 else 1,
                    if (scenario == 3 && i > 21) 21 else i, 100, 100, 100, 100_000,
                    ingress = if (scenario == 1) null else ReceivePressure(queue, 1000, 0, scenario != 7)),
                    now, if (high) 250_000 else 8000)
                if (scenario == 4) c.timing(PacketTiming(0.0, 0, 10_000_000, 40,
                    now - 500_000, now - 1000, windowUs = 500_000, sentBps = 10_000_000), now)
                else if (if (scenario == 5) i == 16L else i >= 21) c.timing(PacketTiming(0.0, 120_000, 4_000_000, 40,
                    now - 500_000, now - 1000, windowUs = 500_000, sentBps = 10_000_000), now)
                if ((scenario == 3 || scenario == 6) && i > 29) break
                assertNull("scenario=$scenario; i=$i", c.tick(now, 0, 60, 8_000_000))
            }
            assertEquals(8_000_000, c.networkBudget)
        }
    }

    @Test fun localContinuityCutAndRateRecoveryPreserveProvenNetworkBudget() {
        val c = controller()
        for (ms in 100L..2500L step 100) step(c, ms, actual = 10_000_000, ingress = ReceivePressure(1000, 1000, 0, true))
        c.tierPolicy(TierRatePolicy(true, 2_500_000, ceiling = 8_000_000, constrainNetwork = false))
        assertEquals("continuity_encoder_cut", step(c, 2600, ingress = ReceivePressure(1000, 1000, 0, true))!!.reason)
        assertEquals(6_800_000, c.bitrate); assertEquals(8_000_000, c.networkBudget)
        assertTrue(c.pacingBudget(2_600_000, true) >= 10_000_000)
        c.tierPolicy(TierRatePolicy(recoveryAllowed = true, ceiling = 8_000_000, constrainNetwork = false))
        var recovered = false
        for (ms in 2700L..10000L step 100) {
            val now = ms * 1000
            c.feedback(NetworkFeedback(1, ms, 100, 100, 100, 100_000, ingress = ReceivePressure(1000, 1000, 0, true)), now, 8000)
            c.timing(PacketTiming(0.0, 0, 12_660_000, 30, now - 50_000, now - 1000, 16_000_000, now - 1000), now)
            if (c.tick(now, 0, 60, c.bitrate.toLong())?.reason == "tier_rate_recovery") recovered = true
            assertEquals(8_000_000, c.networkBudget)
        }
        assertTrue(recovered)
    }

    @Test fun continuityObservationToleratesBriefSevereCongestionBeforeReducingAgain() {
        val c = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0, adaptiveTransport = true)
        c.tierPolicy(TierRatePolicy(ceiling = 8_000_000))
        for (ms in 100L..2000L step 100) step(c, ms)
        c.tierPolicy(TierRatePolicy(observing = true, reductionId = 2_000_000, ceiling = 8_000_000))
        assertEquals("continuity_rate_cut", step(c, 2100)?.reason)
        assertEquals(7_200_000, c.bitrate)
        for (ms in 2200L..12000L step 100) {
            step(c, ms, rtt = 40_000, loss = 4)
            assertEquals("ordinary cut during observation at $ms", 7_200_000, c.bitrate)
        }
        for (ms in 12100L..14000L step 100) step(c, ms, excess = 150_000, rtt = 150_000, loss = 20)
        assertEquals(7_200_000, c.bitrate)
        for (ms in 14100L..19000L step 100) step(c, ms, excess = 350_000, rtt = 150_000, loss = 20)
        assertTrue(c.bitrate < 7_200_000)
    }

    @Test fun tierRecoveryNeedsFreshCapacityAndUsesFivePercentTwoSecondSteps() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        c.tierPolicy(TierRatePolicy(true, 2_000_000, ceiling = 8_000_000))
        step(c, 2100)
        c.tierPolicy(TierRatePolicy(recoveryAllowed = true, ceiling = 8_000_000))
        for (ms in 2200L..9000L step 100) step(c, ms)
        assertEquals(6_800_000, c.bitrate) // target and historical validation are not fresh capacity
        val changes = mutableListOf<Pair<Long, Int>>()
        for (ms in 9100L..17000L step 100) {
            val now = ms * 1000
            c.feedback(NetworkFeedback(1, ms, 100, 100, 100, 100_000, ingress = ReceivePressure(1000, 1000, 0, true)), now, 8000)
            c.timing(PacketTiming(0.0, 0, (c.bitrate + 128_000L) * 5 / 4, 30, now - 50_000, now - 1000,
                16_000_000, now - 1000), now)
            c.tick(now, 0, 60, c.bitrate.toLong())?.let { changes += ms to it.bitrate }
        }
        assertTrue(changes.isNotEmpty())
        assertEquals(7_140_000, changes.first().second)
        assertTrue(changes.zipWithNext().all { (a, b) -> b.first - a.first >= 2000 })
        assertTrue(c.bitrate <= 8_000_000)
    }

    private fun controller() = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0)
    private fun step(c: RealtimeRateController, ms: Long, excess: Long = 0, rtt: Long = 8_000,
        actual: Long = c.bitrate.toLong(), delivered: Long = actual, queue: Long = 0,
        loss: Long = 0, generation: Long = 1, firstSentUs: Long = ms * 1000 - 50_000,
        ingress: ReceivePressure? = null): RateDecision? {
        val now = ms * 1000
        c.feedback(NetworkFeedback(generation, ms, 100, 100, 100 - loss, (100 - loss) * 1000, ingress = ingress), now, rtt)
        c.timing(PacketTiming(if (excess > 0) .1 else 0.0, excess, (delivered + 128_000) * 5 / 4, 20,
            firstSentUs, now - 1_000), now)
        return c.tick(now, queue, 60, actual)
    }

    @Test fun startupBacklogAndThreeHundredMillisecondSpikeDoNotCollapseRate() {
        val c = controller()
        for (ms in 100L..6000L step 100) {
            val spike = ms in 200..500 || ms in 3000..3300
            assertNull(step(c, ms, if (spike) 60_000 else 0, if (spike) 120_000 else 8_000,
                actual = 9_500_000, queue = if (ms < 2000 || spike) 200_000 else 0))
        }
        assertEquals(8_000_000, c.bitrate)
        assertTrue(c.networkHealthy)
    }

    @Test fun localQueueAndSlowEncoderDoNotReduceNetworkCapacity() {
        val c = controller()
        for (ms in 100L..8000L step 100) assertNull(step(c, ms, actual = 14_000_000, queue = 300_000))
        assertEquals(8_000_000, c.networkBudget)
        assertEquals("encoder_response_pending", c.reason)
    }

    @Test fun encoderStillProducingOldRateAfterReductionCannotCauseAnotherNetworkCut() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        for (ms in 2100L..2600L step 100) step(c, ms, 50_000, 50_000)
        val reduced = c.bitrate
        assertEquals(6_800_000, reduced)
        // Reproduce the phone: RTT has recovered, but encoded work/queue still reflect
        // the old bitrate for two seconds. Do not assume synchronous codec adaptation.
        for (ms in 2700L..6000L step 100) {
            step(c, ms, actual = if (ms < 4700) 9_500_000 else c.bitrate.toLong(),
                queue = if (ms < 4700) 280_000 else 0)
            assertTrue("local backlog reduced network budget at $ms", c.networkBudget >= reduced)
        }
        assertEquals(8_000_000, c.bitrate)
    }

    @Test fun repeatedOrPreAdjustmentEvidenceCannotTriggerAnotherCut() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        var cut: Long? = null
        for (ms in 2100L..4000L step 100) if (step(c, ms, 50_000, 50_000) != null) { cut = ms; break }
        val at = requireNotNull(cut)
        assertEquals(6_800_000, c.bitrate)
        for (ms in at + 100..at + 2000 step 100)
            step(c, ms, 50_000, 50_000, firstSentUs = at * 1000 - 100_000)
        assertEquals(6_800_000, c.bitrate)
        assertFalse(c.feedback(NetworkFeedback(1, 1, 100, 100, 50, 50_000), (at + 2100) * 1000, 8_000))
    }

    @Test fun persistentCongestionWaitsForAdjustmentBeforeCuttingAgain() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        val cuts = mutableListOf<Long>()
        for (ms in 2100L..6000L step 100) if (step(c, ms, 50_000, 50_000) != null) cuts += ms
        assertTrue(cuts.size >= 2)
        assertTrue(cuts.zipWithNext().all { (a, b) -> b - a >= 500 })
        assertTrue(c.bitrate > 3_000_000)
    }

    @Test fun severeBottleneckCanConvergeDuringStartupAndRecoveryIgnoresLocalBacklog() {
        val c = controller()
        step(c, 100)
        var reduced = false
        for (ms in 200L..1400L step 100) {
            if (step(c, ms, 120_000, 150_000, delivered = 1_000_000, queue = 200_000, loss = 20) != null) reduced = true
        }
        assertTrue(reduced)
        assertTrue(c.bitrate <= 1_000_000)
        val low = c.bitrate
        for (ms in 1500L..16000L step 100) step(c, ms, queue = 80_000)
        assertTrue("recovery ${c.bitrate} from $low", c.bitrate > low * 4)
        assertEquals(8_000_000, c.bitrate)
        assertEquals(8_000_000, c.networkBudget)
    }

    @Test fun failedProbeRollsBackAndDoesNotImmediatelyProbeAgain() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        for (ms in 2100L..2700L step 100) step(c, ms, 50_000, 50_000)
        val low = c.bitrate
        var probeAt = 0L
        for (ms in 2800L..6000L step 100) {
            if (step(c, ms)?.reason == "healthy_probe") { probeAt = ms; break }
        }
        assertTrue(probeAt > 0)
        var rollbackAt = 0L
        for (ms in probeAt + 100..probeAt + 2000 step 100) {
            val result = step(c, ms, 120_000, 150_000, delivered = low.toLong(), loss = 20)
            if (result != null) { rollbackAt = ms; break }
        }
        assertTrue(rollbackAt > 0)
        assertTrue(c.bitrate <= low)
        for (ms in rollbackAt + 100..rollbackAt + 1900 step 100) assertNull(step(c, ms))
    }

    @Test fun feedbackGapHoldsThenStepsAndDoesNotJumpToFloor() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        for (ms in 2100L..4900L step 100) assertNull(c.tick(ms * 1000, 100_000, 60, 8_000_000))
        assertEquals(6_400_000, c.tick(5_000_000, 100_000, 60, 8_000_000)?.bitrate)
        assertNull(c.tick(5_500_000, 100_000, 60, 8_000_000))
        assertEquals(5_120_000, c.tick(6_000_000, 100_000, 60, 8_000_000)?.bitrate)
    }

    @Test fun feedbackTimeoutCutsTransportWithoutRaisingLowerTierEncoderTarget() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        assertEquals(6_400_000, c.tick(5_000_000, 0, 60, 8_000_000)?.bitrate)
        c.updateGeneration(2, 500_000, 16_000_000, 5_000_000, 128_000, true, 5_100_000)
        c.tierPolicy(TierRatePolicy(ceiling = 5_000_000))
        assertNull(c.tick(6_000_000, 0, 30, 6_000_000)) // new generation gets a full grace period
        assertNull(c.tick(8_000_000, 0, 30, 6_000_000))
        val cut = requireNotNull(c.tick(8_200_000, 0, 30, 6_000_000))
        assertEquals("feedback_timeout_step", cut.reason)
        assertEquals(5_120_000, cut.networkBudget)
        assertEquals(5_000_000, cut.bitrate) // was incorrectly raised to 5.12M
        assertNull(c.tick(8_700_000, 0, 30, 6_000_000))
        val next = requireNotNull(c.tick(9_200_000, 0, 30, 6_000_000))
        assertEquals(4_096_000, next.networkBudget); assertEquals(4_096_000, next.bitrate)
        for (second in 11L..28L) c.tick(second * 1_000_000, 0, 30, 1_000_000)
        assertEquals(500_000, c.networkBudget); assertEquals(500_000, c.bitrate)
    }

    @Test fun receiverAndNetworkProtectiveCutsAlsoPreserveLowerEncoderTarget() {
        for (receiverPressure in listOf(true, false)) {
            val c = controller()
            for (ms in 100L..2000L step 100) step(c, ms)
            c.updateGeneration(2, 500_000, 16_000_000, 5_000_000, 128_000, true, 2_000_000)
            var cut: RateDecision? = null
            for (ms in 2100L..4000L step 100) {
                cut = if (receiverPressure) step(c, ms, generation = 2, ingress = ReceivePressure(60_000, 30_000, 0, true))
                    else step(c, ms, generation = 2, excess = 150_000, rtt = 150_000, loss = 20, delivered = 10_000_000)
                if (cut != null) break
            }
            assertNotNull(cut)
            assertEquals(if (receiverPressure) "receiver_backlog" else "network_loss", cut!!.reason)
            assertEquals(6_800_000, cut.networkBudget); assertEquals(5_000_000, cut.bitrate)
        }
    }

    @Test fun trackUpdatesPreserveBudgetAndAudioUpdatesPreserveResponseDeadline() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        for (ms in 2100L..2600L step 100) step(c, ms, 50_000, 50_000)
        val budget = c.networkBudget
        c.updateGeneration(2, 500_000, 16_000_000, 8_000_000, 0, false, 2_650_000)
        assertEquals(budget, c.bitrate)
        assertNull(step(c, 2700, 50_000, 50_000, generation = 2))
        assertEquals(RateState.SETTLING, c.state)
        c.updateGeneration(3, 500_000, 8_000_000, 3_000_000, 0, true, 2_800_000)
        assertEquals(budget, c.networkBudget)
        assertEquals(3_000_000, c.bitrate)
        assertFalse(c.adaptationReady)
    }

    @Test fun staticLowProductionDoesNotInventCapacityOrCollapseOnMissingFeedback() {
        val c = controller()
        for (ms in 100L..10000L step 100) {
            c.feedback(NetworkFeedback(1, ms, 100, 0, 0, 0), ms * 1000, 8_000)
            assertNull(c.tick(ms * 1000, 0, 10, 50_000))
        }
        assertEquals(8_000_000, c.bitrate)
        assertEquals(0, c.validatedBitrate)
        assertEquals(RateState.STABLE, c.state)
    }

    @Test fun sourceBelowTargetCanStillRevealRealNetworkCongestion() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms, actual = 1_000_000)
        for (ms in 2100L..4000L step 100) step(c, ms, 50_000, 50_000, actual = 1_000_000, delivered = 500_000)
        assertTrue(c.networkBudget < 8_000_000)
        assertTrue(c.networkCongested)
    }

    @Test fun encoderResponseObservationRestartsForNewTarget() {
        val monitor = EncoderResponseMonitor()
        assertFalse(monitor.unresponsive(0, 1_000_000, 4_000_000, 50_000))
        assertFalse(monitor.unresponsive(1_900_000, 800_000, 4_000_000, 50_000))
        assertFalse(monitor.unresponsive(2_000_000, 800_000, 4_000_000, 50_000))
        assertTrue(monitor.unresponsive(3_900_000, 800_000, 4_000_000, 50_000))
    }

    @Test fun repeatedTimingCannotReuseOneHighRttAsMultipleConfirmations() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms)
        c.feedback(NetworkFeedback(1, 2100, 100, 100, 100, 100_000), 2_100_000, 100_000)
        for (ms in 2100L..2900L step 100) {
            c.feedback(NetworkFeedback(1, ms + 1, 100, 100, 100, 100_000), ms * 1000, null)
            c.timing(PacketTiming(0.0, 0, 10_160_000, 30, ms * 1000 - 50_000, ms * 1000 - 1000), ms * 1000)
            assertNull(c.tick(ms * 1000, 0, 60, 8_000_000))
        }
        assertEquals(8_000_000, c.bitrate)
    }

    @Test fun admissionUsesWireCostAudioReserveAndDoesNotChangePacerDebt() {
        val pacer = MediaPacer(8_000_000, 128_000)
        val finish = pacer.completionUs(100_000, 88, 100_000)
        assertTrue(finish > 100_000)
        assertTrue(finish < 200_000)
        assertEquals(0L, pacer.waitUs(100_000))
        pacer.update(500_000)
        assertTrue(pacer.completionUs(100_000, 88, 100_000) > 600_000)
    }

    @Test fun trackerObservationBoundaryRejectsPacketsSentBeforeAdjustment() {
        val tracker = PacketFeedbackTracker()
        tracker.sent(5, 1, 1000, 100_000)
        tracker.sent(5, 2, 1000, 200_000)
        tracker.beginObservation(150_000)
        val report = RtcpPacket.Congestion(7, listOf(CongestionBlock(5, 1, listOf(0x8000, 0x8000))), 20000)
        val timing = requireNotNull(tracker.feedback(report, 250_000))
        assertEquals(1, timing.samples)
        assertEquals(200_000L, timing.firstSentUs)
        assertEquals(200_000L, timing.lastSentUs)
        assertNull(tracker.feedback(report, 250_001))
    }

    @Test fun delayedTimingKeepsAcknowledgedWindowAndCannotReuseDuplicateReports() {
        for (delayUs in listOf(600_000L, 1_400_000L, 3_000_000L)) {
            val tracker = PacketFeedbackTracker()
            val receiver = CongestionReception(7)
            repeat(160) { i ->
                tracker.sent(7, i, 1100, i * 5_000L)
                receiver.receive(i, i * 5_000L + 20_000)
            }
            val receiverNow = 820_000L
            val stamp = (SenderClock(0, 0).ntp(receiverNow) ushr 16) and 0xffff_ffffL
            val report = RtcpPacket.Congestion(9, listOf(requireNotNull(receiver.report(receiverNow))), stamp)
            val timing = requireNotNull(tracker.feedback(report, receiverNow + delayUs))
            assertEquals(101, timing.samples)
            assertEquals(295_000L, timing.firstSentUs)
            assertEquals(795_000L, timing.lastSentUs)
            assertEquals(500_000L, timing.windowUs)
            assertTrue(timing.acknowledgedBps in 1_790_000..1_820_000)
            assertTrue(timing.deliveryBps in 1_790_000..1_820_000)
            assertNull(tracker.feedback(report, receiverNow + delayUs + 100_000))
        }
    }

    @Test fun freshDeliveryWithoutTimingDoesNotPretendFeedbackWasLostOrPermitProbes() {
        for (decodeOnly in listOf(false, true)) {
            val c = controller()
            for (ms in 100L..2000L step 100) step(c, ms)
            for (ms in 2100L..12000L step 100) {
                val now = ms * 1000
                c.feedback(NetworkFeedback(1, ms, 100, 100, if (decodeOnly) 0 else 100, 100_000,
                    decoded = if (decodeOnly) 3 else 0, playbackWindowMs = if (decodeOnly) 100 else 0), now, 1_400_000)
                assertNull(c.tick(now, 0, 30, 5_000_000))
            }
            assertEquals(8_000_000, c.networkBudget)
            assertEquals("timing_feedback_pending", c.reason)
            assertFalse(c.networkHealthy)
            assertFalse(c.adaptationReady)
            assertEquals(8_000_000, c.pacingBudget(12_000_000, true))
        }
    }

    @Test fun delayedDeliveryMeasurementDoesNotAuthorizeFreshCapacityProbe() {
        val c = controller()
        c.feedback(NetworkFeedback(1, 1, 100, 100, 100, 100_000,
            ingress = ReceivePressure(1000, 1000, 0, true)), 2_000_000, 8000)
        c.timing(PacketTiming(0.0, 0, 10_000_000, 100, 500_000, 1_000_000,
            deliveryBps = 16_000_000, deliveryLastSentUs = 1_000_000), 2_000_000)
        assertEquals(0L, c.capacityBps)
        assertEquals(8_000_000, c.pacingBudget(2_000_000, true))
    }

    @Test fun missingTimingDoesNotDisableIndependentContinuityAndReceiverPressure() {
        for (receiverPressure in listOf(false, true)) {
            val c = controller()
            for (ms in 100L..2000L step 100) step(c, ms)
            for (ms in 2100L..4000L step 100) {
                c.feedback(NetworkFeedback(1, ms, 100, 100, 100, 100_000), ms * 1000, 8000)
                assertNull(c.tick(ms * 1000, 0, 60, 8_000_000))
            }
            if (!receiverPressure) c.tierPolicy(TierRatePolicy(true, 4_000_000, ceiling = 8_000_000))
            var decision: RateDecision? = null
            for (ms in 4100L..4700L step 100) {
                c.feedback(NetworkFeedback(1, ms, 100, 100, 100, 100_000,
                    ingress = if (receiverPressure) ReceivePressure(60_000, 30_000, 0, true) else null), ms * 1000, 8000)
                decision = c.tick(ms * 1000, 0, 60, 8_000_000)
                if (decision != null) break
            }
            assertEquals(if (receiverPressure) "receiver_backlog" else "continuity_rate_cut", decision?.reason)
        }
    }

    @Test fun freshAppWithoutVideoProgressStillProtectsTransportAndDuplicatesCannotFakeDelivery() {
        for (duplicate in listOf(false, true)) {
            val c = controller()
            for (ms in 100L..2000L step 100) step(c, ms)
            for (ms in 2100L..4900L step 100) {
                c.feedback(NetworkFeedback(1, if (duplicate) 2000 else ms, 100, 100,
                    if (duplicate) 100 else 0, 0, audioReceived = 10, decoded = 3, playbackWindowMs = 0), ms * 1000, 8000)
                assertNull(c.tick(ms * 1000, 0, 60, 8_000_000))
            }
            if (!duplicate) c.feedback(NetworkFeedback(1, 5000, 100, 100, 0, 0), 5_000_000, 8000)
            val cut = requireNotNull(c.tick(5_000_000, 0, 60, 8_000_000))
            assertEquals(if (duplicate) "feedback_timeout_step" else "media_delivery_timeout_step", cut.reason)
            assertEquals(6_400_000, cut.bitrate)
        }
    }

    @Test fun receiverBurstCanDrainWithoutNetworkCutsAndPersistentBacklogIsAttributedSeparately() {
        val c = controller()
        for (ms in 100L..2000L step 100) step(c, ms, ingress = ReceivePressure(1000, 1000, 0, true))
        for ((i, age) in listOf(100_000L, 80_000, 60_000, 40_000, 20_000, 5000).withIndex()) {
            assertNull(step(c, 2100L + i * 200, rtt = 150_000, ingress = ReceivePressure(age, 1000, 0, true)))
        }
        assertEquals(8_000_000, c.networkBudget)
        val decisions = mutableListOf<RateDecision>()
        for (ms in 3300L..4300L step 200)
            step(c, ms, ingress = ReceivePressure(60_000, 30_000, 0, true))?.let(decisions::add)
        assertEquals(1, decisions.size)
        assertEquals("receiver_backlog", decisions.single().reason)
        assertFalse(c.networkCongested)
        assertTrue(c.receiverCongested)
    }

    @Test fun receiverOverflowNeedsFreshRepeatedEvidenceAndCatchUpRequiresVerifiedReceiverHeadroom() {
        val c = controller()
        for (ms in 100L..2500L step 100) step(c, ms, actual = 10_000_000, ingress = ReceivePressure(1000, 1000, 0, true))
        assertEquals(12_500_000, c.pacingBudget(2_500_000, true)) // bounded 100ms probe
        assertEquals(10_000_000, c.pacingBudget(2_650_000, true)) // unconfirmed probe expires
        assertEquals(8_000_000, c.pacingBudget(2_500_000, false))
        assertEquals(8_000_000, c.pacingBudget(3_000_000, true))
        assertNull(step(c, 2600, ingress = ReceivePressure(5000, 5000, 3, true)))
        assertEquals(8_000_000, c.pacingBudget(2_600_000, true))
        assertEquals("receiver_backlog", step(c, 2800, ingress = ReceivePressure(5000, 5000, 4, true))?.reason)
        assertEquals(6_800_000, c.networkBudget)
    }

    @Test fun persistentEncoderOvershootLowersProductionWhileRetainingHealthyTransportBudget() {
        val c = controller()
        var reduced = false
        for (ms in 100L..4000L step 100) {
            val result = step(c, ms, actual = 14_000_000, queue = 40_000, ingress = ReceivePressure(1000, 1000, 0, true))
            if (result != null) { assertEquals("encoder_output_pressure", result.reason); reduced = true }
            assertEquals(8_000_000, c.networkBudget)
        }
        assertTrue(reduced)
        assertEquals(6_800_000, c.bitrate)
    }

    @Test fun packetTrainValidatesActualDeliveredRateButSparseFramesDoNotInventBurstCapacity() {
        fun measure(spacing: Long): PacketTiming {
            val tracker = PacketFeedbackTracker()
            val receiver = CongestionReception(7)
            repeat(100) { i ->
                tracker.sent(7, i, 1100, i * spacing)
                receiver.receive(i, i * spacing + 20_000)
            }
            val receiverNow = 100 * spacing + 20_000
            val stamp = (SenderClock(0, 0).ntp(receiverNow) ushr 16) and 0xffff_ffffL
            return requireNotNull(tracker.feedback(RtcpPacket.Congestion(9, listOf(requireNotNull(receiver.report(receiverNow))), stamp), receiverNow))
        }
        val train = measure(1000)
        assertEquals(9_024_000L, train.sentBps)
        assertTrue(train.deliveryBps in 8_800_000..9_024_000)
        assertEquals(0L, measure(10_000).deliveryBps)
    }

    @Test fun catchUpProbeCannotRepeatBeforeCooldownOrSurviveReceiverPressure() {
        val c = controller()
        for (ms in 100L..2500L step 100) step(c, ms, ingress = ReceivePressure(1000, 1000, 0, true))
        assertEquals(10_000_000, c.pacingBudget(2_500_000, true))
        assertEquals(8_000_000, c.pacingBudget(2_650_000, true))
        step(c, 2700, ingress = ReceivePressure(1000, 1000, 0, true))
        assertEquals(8_000_000, c.pacingBudget(2_700_000, true))
        step(c, 3600, ingress = ReceivePressure(1000, 1000, 0, true))
        assertEquals(10_000_000, c.pacingBudget(3_600_000, true))
        step(c, 3650, ingress = ReceivePressure(1000, 30_000, 1, true))
        assertEquals(8_000_000, c.pacingBudget(3_650_000, true))
    }
}
