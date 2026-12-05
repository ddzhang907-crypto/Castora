package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.ReceivePressure
import com.echo.xcast.wire.transport.unwrapRtp

/** XCast policy, not a full GoogCC port. Only fresh remote evidence changes the network budget. */
class RealtimeRateController(private var generation: Long, private var minimum: Int, private var maximum: Int,
    initial: Int, startedUs: Long, private var audioBitrate: Int = 128_000,
    private val adaptiveTransport: Boolean = false) : RateControl {
    override var bitrate = initial.coerceIn(minimum, maximum)
        private set
    override var networkBudget = bitrate
        private set
    override var state = RateState.STARTUP
        private set
    override var reason = "startup"
        private set
    override var networkHealthy = false
        private set
    override var networkCongested = false
        private set
    override var receiverCongested = false
        private set
    private var tierPolicy: TierRatePolicy? = null
    private var handledReductionId = Long.MIN_VALUE
    private var rateRecoveryAfterUs = 0L
    override var minimumRttUs: Long? = null
        private set
    override var capacityBps = 0L
        private set
    override var capacityAtUs = Long.MIN_VALUE
        private set
    override fun tierPolicy(value: TierRatePolicy) { tierPolicy = value }
    override val receiverQueueUs: Long get() = ingress?.queueUs ?: 0
    private var ingress: ReceivePressure? = null
    private var ingressAtUs = Long.MIN_VALUE / 2
    private var newIngress = false
    private var receiverBadSinceUs: Long? = null
    private var receiverBadSamples = 0
    private var receiverOverflowSamples = 0
    private var previousReceiverQueueUs = 0L
    private var encoderPressureSinceUs: Long? = null
    private var encoderHoldUntilUs = 0L
    private var confirmedPacing = 0
    private var pacingConfirmedAtUs = Long.MIN_VALUE / 2
    private var pacingProbeUntilUs = 0L
    private var pacingProbeAfterUs = 0L
    private var pacingProbeBudget = 0
    override fun pacingBudget(nowUs: Long, catchingUp: Boolean): Int {
        val receive = ingress ?: return networkBudget
        if (!catchingUp || !networkHealthy || receiverCongested || nowUs - ingressAtUs > 300_000 ||
            !receive.kernelTimestamps || receive.queueUs > 10_000 || receive.droppedPackets > 0) return networkBudget
        val verified = maxOf(networkBudget, validatedBitrate,
            if (nowUs - pacingConfirmedAtUs < 10_000_000) confirmedPacing else 0).coerceAtMost(maximum)
        if (nowUs < pacingProbeUntilUs) return pacingProbeBudget
        // A small, time-limited probe is how spare capacity is established; a sparse
        // desktop cannot validate it through a one-second average. Never keep an
        // unacknowledged probe rate, or stack repeated probes on top of each other.
        if (nowUs >= pacingProbeAfterUs && nowUs >= settleUntilUs) {
            pacingProbeBudget = minOf(maximum, networkBudget * 2, (verified * 1.25).toInt())
            pacingProbeUntilUs = nowUs + 100_000; pacingProbeAfterUs = nowUs + 1_000_000
            return pacingProbeBudget
        }
        return verified
    }
    override var adaptationReady = false
        private set
    override var validatedBitrate = 0
        private set
    override var rttUs: Long? = null
        private set
    override val networkExcessUs: Long get() = timing?.excessUs ?: 0
    private var recoveryCeiling = bitrate
    private var sequence: Long? = null
    private var lastFeedbackUs = startedUs
    private var timingAtUs = startedUs
    private var lastDeliveryUs = startedUs
    private var lastTimingSendUs = Long.MIN_VALUE
    private var timing: PacketTiming? = null
    private var newTiming = false
    private var lastTickUs = startedUs
    private var videoStarted = false
    private var warmupUntilUs = startedUs + 1_500_000
    private var adjustedAtUs = Long.MIN_VALUE / 2
    private var settleUntilUs = startedUs
    private var probeAfterUs = startedUs
    private var probeRollback: Int? = null
    private var lastTimeoutCutUs = startedUs
    private var badSinceUs: Long? = null
    private var badSamples = 0
    private var severeSinceUs: Long? = null
    private var severeSamples = 0
    private var deepQueueSinceUs: Long? = null
    private var healthySinceUs: Long? = null
    private var lastObservationUs = startedUs
    private var lastPlaybackUs = 0L
    private var newRtt = false
    private var rttAtUs = startedUs
    private var decodeQueue = 0L
    private val rtts = ArrayDeque<Pair<Long, Long>>()
    // RR observations survive missing CCFB; rate/track changes discard them.
    private val delayReports = ArrayDeque<Pair<Long, Boolean>>()
    private var rttPressureSinceUs: Long? = null
    private val reports = ArrayDeque<Pair<Long, NetworkFeedback>>()

    override val lossPercent: Double get() {
        val expected = reports.sumOf { it.second.videoExpected }
        return if (expected <= 0) 0.0 else
            (expected - reports.sumOf { it.second.videoReceived }).coerceAtLeast(0) * 100.0 / expected
    }
    override fun feedbackAgeUs(nowUs: Long) = (nowUs - lastFeedbackUs).coerceAtLeast(0)
    override fun decodeQueueUs(nowUs: Long) = if (nowUs - lastPlaybackUs < 1_000_000) decodeQueue else 0L
    fun feedbackDiagnostic(nowUs: Long) = "timingAgeUs=${nowUs - timingAtUs} deliveryAgeUs=${nowUs - lastDeliveryUs} " +
        "timingBoundaryAgeUs=${nowUs - adjustedAtUs} offeredBps=${timing?.sentBps ?: 0} " +
        "rttWatchUs=${rttPressureSinceUs?.let { nowUs - it } ?: 0} " +
        "ingressAgeUs=${if (ingress == null) "unknown" else nowUs - ingressAtUs} kernelTimestamps=${ingress?.kernelTimestamps} " +
        "ingressDrops=${ingress?.droppedPackets} validatedBps=$validatedBitrate confirmedPacingBps=$confirmedPacing " +
        "confirmedAgeUs=${if (confirmedPacing == 0) "unknown" else nowUs - pacingConfirmedAtUs} " +
        "probeBps=$pacingProbeBudget probeRemainingUs=${(pacingProbeUntilUs - nowUs).coerceAtLeast(0)} " +
        "probeCooldownUs=${(pacingProbeAfterUs - nowUs).coerceAtLeast(0)} settleRemainingUs=${(settleUntilUs - nowUs).coerceAtLeast(0)} " +
        "encoderPressureUs=${encoderPressureSinceUs?.let { nowUs - it } ?: 0} encoderHoldUs=${(encoderHoldUntilUs - nowUs).coerceAtLeast(0)}"

    override fun timing(value: PacketTiming, nowUs: Long) {
        // Old/overlapping reports cannot provide another observation of the same packets.
        if (value.samples <= 0 || value.lastSentUs <= lastTimingSendUs || value.firstSentUs < adjustedAtUs) return
        lastTimingSendUs = value.lastSentUs
        timing = value; timingAtUs = nowUs; newTiming = true
        val receive = ingress
        if (value.deliveryBps > 0 && nowUs - value.deliveryLastSentUs in 0..500_000 &&
            receive?.kernelTimestamps == true && receive.queueUs < 10_000 &&
            receive.droppedPackets == 0L && nowUs - ingressAtUs < 300_000 && value.excessUs < 10_000) {
            val delivered = (value.deliveryBps * 4 / 5 - audioBitrate).coerceAtLeast(0).toInt()
            capacityBps = delivered.toLong(); capacityAtUs = value.deliveryLastSentUs
            confirmedPacing = maxOf(confirmedPacing, minOf(maximum, maxOf(networkBudget, pacingProbeBudget), delivered))
            pacingConfirmedAtUs = nowUs
        }
    }

    override fun feedback(value: NetworkFeedback, nowUs: Long, rtt: Long?): Boolean {
        if (value.generation != generation || value.intervalMs !in 1..2000 ||
            sequence?.let { unwrapRtp(value.sequence, it, 32) <= it } == true) return false
        sequence = sequence?.let { unwrapRtp(value.sequence, it, 32) } ?: value.sequence
        lastFeedbackUs = nowUs
        if (value.videoReceived > 0 || value.playbackWindowMs > 0 && value.decoded > 0) lastDeliveryUs = nowUs
        value.ingress?.let { ingress = it; ingressAtUs = nowUs; newIngress = true }
        reports += nowUs to value
        while (reports.size > 16 || reports.firstOrNull()?.let { nowUs - it.first >= 500_000 } == true) reports.removeFirst()
        if (rtt != null && rtt in 0..2_000_000) {
            minimumRttUs = minOf(minimumRttUs ?: rtt, rtt)
            rttUs = rtt; rttAtUs = nowUs; newRtt = true; rtts += nowUs to rtt
            while (rtts.size > 128 || rtts.firstOrNull()?.let { nowUs - it.first > 10_000_000 } == true) rtts.removeFirst()
            if (adaptiveTransport && nowUs >= settleUntilUs && nowUs - rtt >= adjustedAtUs) {
                val receive = value.ingress
                val clean = receive?.kernelTimestamps == true && receive.queueUs <= 20_000 &&
                    receive.droppedPackets == 0L && value.videoReceived > 0
                val high = clean && rtt > 200_000 && rtt - requireNotNull(minimumRttUs) > 100_000
                delayReports += nowUs to high
                while (delayReports.size > 16 || nowUs - delayReports.first().first > 2_000_000) delayReports.removeFirst()
            }
        }
        if (value.playbackWindowMs > 0) { lastPlaybackUs = nowUs; decodeQueue = value.decodeQueueUs }
        return true
    }

    /** Preserve the network estimate/adjustment deadline, including when only audio changes. */
    fun updateGeneration(generation: Long, minimum: Int, maximum: Int, initial: Int, audioBitrate: Int,
        videoChanged: Boolean, nowUs: Long) {
        this.generation = generation; this.minimum = minimum; this.maximum = maximum; this.audioBitrate = audioBitrate
        sequence = null; reports.clear(); newRtt = false
        delayReports.clear(); rttPressureSinceUs = null
        ingress = null; newIngress = false; receiverBadSinceUs = null; receiverBadSamples = 0; receiverOverflowSamples = 0; receiverCongested = false
        networkBudget = networkBudget.coerceIn(minimum, maximum)
        recoveryCeiling = maxOf(recoveryCeiling, initial).coerceIn(minimum, maximum)
        if (videoChanged) {
            capacityBps = 0; capacityAtUs = Long.MIN_VALUE
            bitrate = minOf(initial, networkBudget).coerceIn(minimum, maximum)
            warmupUntilUs = nowUs + 1_500_000; adaptationReady = false
            lastPlaybackUs = 0; decodeQueue = 0; resetEvidence()
            // A new encoder/SSRC gets its own feedback grace period; old missing samples
            // must not immediately cut the new tier before it has delivered any traffic.
            lastFeedbackUs = nowUs; timingAtUs = nowUs; lastDeliveryUs = nowUs; lastTimeoutCutUs = nowUs
            timing = null; newTiming = false; lastTimingSendUs = Long.MIN_VALUE
            adjustedAtUs = nowUs; networkHealthy = false; networkCongested = false
        }
    }

    override fun tick(nowUs: Long, queueAgeUs: Long, producedFrames: Int, encodedBitrate: Long): RateDecision? {
        if (nowUs - lastTickUs < 100_000) return null
        lastTickUs = nowUs
        if (!videoStarted && producedFrames > 0) { videoStarted = true; warmupUntilUs = nowUs + 1_500_000 }
        adaptationReady = videoStarted && nowUs >= warmupUntilUs && nowUs >= settleUntilUs &&
            feedbackAgeUs(nowUs) < 500_000 && nowUs - timingAtUs < 500_000
        // A source below its encoder target can still exceed a genuinely slow link.
        // Demand is required for capacity probes, not for observing real congestion.
        val active = producedFrames >= 8 && encodedBitrate >= 100_000
        val feedbackAbsentUs = nowUs - lastFeedbackUs
        val timingAbsentUs = nowUs - timingAtUs
        val deliveryAbsentUs = nowUs - lastDeliveryUs
        if (!active) lastDeliveryUs = nowUs // idle content is not a stalled delivery path
        if (!active || feedbackAbsentUs >= 1_000_000 || timingAbsentUs >= 1_000_000) rttPressureSinceUs = null
        if (!active || feedbackAbsentUs >= 1_000_000) {
            receiverBadSinceUs = null; receiverBadSamples = 0; receiverOverflowSamples = 0; receiverCongested = false
        }
        if (maxOf(feedbackAbsentUs, timingAbsentUs) >= 500_000) { networkHealthy = false; resetEvidence() }
        val absentUs = maxOf(feedbackAbsentUs, deliveryAbsentUs)
        if (active && absentUs >= 1_000_000) {
            state = RateState.FEEDBACK_HOLD
            reason = if (feedbackAbsentUs >= 1_000_000) "feedback_missing" else "media_delivery_stalled"
            if (absentUs >= (if (adaptiveTransport) 5_000_000 else 3_000_000) &&
                nowUs - lastTimeoutCutUs >= (if (adaptiveTransport) 5_000_000 else 1_000_000)) {
                lastTimeoutCutUs = nowUs
                return adjust((networkBudget * if (adaptiveTransport) .9 else .8).toInt(), nowUs,
                    if (feedbackAbsentUs >= 3_000_000) "feedback_timeout_step" else "media_delivery_timeout_step",
                    if (adaptiveTransport) 2_000_000 else 1_000_000)
            }
            return null
        }
        if (nowUs < settleUntilUs) { state = RateState.SETTLING; reason = "await_response"; return null }
        // High RTT alone may come from reverse-path/driver delay. Require a forward
        // delivery deficit too, permitting a delayed CCFB observation up to one second.
        while (delayReports.firstOrNull()?.let { nowUs - it.first > 2_000_000 } == true) delayReports.removeFirst()
        val forwardPressure = timing?.let { nowUs - timingAtUs < 1_000_000 && it.firstSentUs >= adjustedAtUs &&
            it.windowUs >= 400_000 && it.excessUs > 80_000 && it.delayGrowthUs > -10_000 &&
            it.sentBps > 0 && it.acknowledgedBps > 0 && it.acknowledgedBps < it.sentBps * 9 / 10 } == true
        var persistentRtt = false
        if (adaptiveTransport && active && forwardPressure && nowUs >= warmupUntilUs && delayReports.size >= 4 &&
            delayReports.last().second && nowUs - delayReports.last().first < 500_000 &&
            delayReports.last().first - delayReports.first().first >= 1_000_000) {
            val high = delayReports.count { it.second }
            if (high >= 4 && high * 2 >= delayReports.size) {
                persistentRtt = true
                if (rttPressureSinceUs == null) rttPressureSinceUs = nowUs
            }
        }
        if (!persistentRtt) rttPressureSinceUs = null
        if (rttPressureSinceUs?.let { nowUs - it >= 5_000_000 } == true) {
            networkHealthy = false; networkCongested = true; validatedBitrate = 0
            probeRollback = null; state = RateState.CONGESTED
            return adjust((networkBudget * .9).toInt(), nowUs, "persistent_network_rtt", responseWindow())
        }
        val tier = tierPolicy
        if (tier != null && tier.reductionId > handledReductionId && nowUs >= warmupUntilUs && active) {
            handledReductionId = tier.reductionId
            // Local decoder/recovery pressure is not evidence of lost network capacity.
            if (!tier.constrainNetwork) {
                val next = (bitrate * if (adaptiveTransport) .9 else .85).toInt().coerceAtLeast(minimum)
                if (next == bitrate) return null
                bitrate = next; reason = "continuity_encoder_cut"
                encoderHoldUntilUs = nowUs + 3_000_000
                return RateDecision(bitrate, reason, networkBudget, state)
            }
            return adjust((minOf(bitrate, networkBudget) * if (adaptiveTransport) .9 else .85).toInt(), nowUs, "continuity_rate_cut", responseWindow())
        }
        if (newIngress && active) {
            newIngress = false
            val receive = requireNotNull(ingress)
            val falling = receive.droppedPackets == 0L && receive.queueUs + 5_000 < previousReceiverQueueUs
            previousReceiverQueueUs = receive.queueUs
            if (adaptiveTransport && falling) {
                receiverBadSinceUs = null; receiverBadSamples = 0; receiverOverflowSamples = 0
            }
            if (receive.queueUs > 20_000 || receive.droppedPackets > 0) {
                networkHealthy = false
                val since = receiverBadSinceUs ?: nowUs.also { receiverBadSinceUs = it }
                receiverBadSamples++
                receiverOverflowSamples = if (receive.droppedPackets > 0) receiverOverflowSamples + 1 else 0
                reason = if (falling) "receiver_draining" else "receiver_backlog"
                // One burst is tolerated. Two real overflow reports, or persistent pressure,
                // constrain the offered load without interpreting it as a slow network path.
                val overflow = receiverOverflowSamples >= 2 && nowUs - since >= (if (adaptiveTransport) 5_000_000 else 200_000)
                val persistent = receiverBadSamples >= 3 && nowUs - since >= (if (adaptiveTransport) 5_000_000 else 600_000) && !falling
                if (overflow || persistent) {
                    receiverCongested = true; validatedBitrate = 0
                    if (tier?.observing == true && !overflow) return null
                    return adjust((networkBudget * if (adaptiveTransport) .9 else .85).toInt(), nowUs, "receiver_backlog", responseWindow())
                }
            } else {
                receiverBadSinceUs = null; receiverBadSamples = 0; receiverOverflowSamples = 0; receiverCongested = false
            }
        }
        val observed = timing?.takeIf { newTiming && nowUs - timingAtUs < 500_000 && it.samples >= 5 && it.firstSentUs >= adjustedAtUs }
        newTiming = false
        if (observed == null || !active || feedbackAgeUs(nowUs) >= 500_000) {
            if (!active) {
                resetEvidence(); networkHealthy = false; reason = "application_limited"
                state = if (nowUs < warmupUntilUs) RateState.STARTUP else RateState.STABLE
            } else if (timingAbsentUs >= 1_000_000) {
                // APP and video delivery are alive. Missing timing alone cannot fabricate
                // loss; the independent continuity/receiver-pressure checks above still run.
                state = RateState.FEEDBACK_HOLD; reason = "timing_feedback_pending"
            }
            return null
        }
        if (nowUs - lastObservationUs >= 500_000) resetEvidence()
        lastObservationUs = nowUs
        // Without kernel timestamps local socket waiting can also contaminate CCFB/RTT.
        val localBacklog = nowUs - ingressAtUs < 500_000 && (ingress?.queueUs ?: 0) > 20_000
        val inflation = if (!localBacklog && nowUs - rttAtUs < 500_000)
            (rttUs ?: 0) - (rtts.minOfOrNull { it.second } ?: 0) else 0L
        if (observed.excessUs > (if (adaptiveTransport) 250_000 else 120_000) &&
            (!adaptiveTransport || observed.delayGrowthUs > -10_000)) {
            if (deepQueueSinceUs == null) deepQueueSinceUs = nowUs
        } else deepQueueSinceUs = null
        val actualOffered = if (adaptiveTransport) observed.sentBps else (encodedBitrate + audioBitrate) * 5 / 4
        val growing = observed.delayGrowthUs >= (if (adaptiveTransport) 20_000 else 10_000) && observed.windowUs >= 400_000 &&
            (!adaptiveTransport || observed.excessUs > 80_000) &&
            observed.acknowledgedBps > 0 && observed.acknowledgedBps < actualOffered * 9 / 10
        val deepQueue = deepQueueSinceUs?.let { nowUs - it >= 1_000_000 } == true
        val severe = if (adaptiveTransport) lossPercent > 10 && inflation > 20_000 || deepQueue
            else observed.excessUs > 100_000 || lossPercent > 10 && inflation > 20_000
        val badReason = if (adaptiveTransport) when {
            !localBacklog && lossPercent > 5 && inflation > 50_000 -> "network_loss"
            (!localBacklog || ingress?.kernelTimestamps == true) && (growing || deepQueue) -> "network_delay"
            else -> null
        } else when {
            !localBacklog && lossPercent > 10 && inflation > 20_000 -> "network_loss"
            (!localBacklog || ingress?.kernelTimestamps == true) &&
                (observed.excessUs > 30_000 || observed.trend > .015 && observed.excessUs > 15_000) -> "network_delay"
            inflation > 20_000 -> "network_rtt"
            else -> null
        }
        // CCFB may arrive faster than RR. Repeating one RTT/loss observation is not
        // three independent confirmations, even when the packet timing is new.
        if ((badReason == "network_rtt" || badReason == "network_loss") && !newRtt) return null
        newRtt = false
        if (severe) {
            if (severeSinceUs == null) severeSinceUs = nowUs
            severeSamples++
        } else { severeSinceUs = null; severeSamples = 0 }
        if (badReason != null) {
            healthySinceUs = null; networkHealthy = false
            if (badSinceUs == null) badSinceUs = nowUs
            badSamples++
            val emergency = severeSamples >= 3 && nowUs - requireNotNull(severeSinceUs) >= (if (adaptiveTransport) 5_000_000 else 200_000) &&
                (!adaptiveTransport || nowUs >= warmupUntilUs)
            val confirmed = nowUs >= warmupUntilUs && badSamples >= 3 && nowUs - requireNotNull(badSinceUs) >= (if (adaptiveTransport) 5_000_000 else 500_000)
            state = if (nowUs < warmupUntilUs) RateState.STARTUP else RateState.OBSERVING
            reason = if (state == RateState.STARTUP) "startup" else badReason
            if (!emergency && !confirmed) return null
            if (tier?.observing == true && !emergency) { reason = "continuity_observing"; return null }
            networkCongested = true; validatedBitrate = 0
            var next = (networkBudget * if (adaptiveTransport) .9 else .85).toInt()
            // ACK rate includes audio/headers. Only a confirmed severe bottleneck may take a large step.
            val ackVideo = acknowledgedVideo(observed)
            if (!adaptiveTransport && emergency && ackVideo > 0 && encodedBitrate >= bitrate * 4L / 5)
                next = minOf(next, (ackVideo * .9).toInt())
            probeRollback?.let { next = minOf(next, it); probeAfterUs = nowUs + 2_000_000 }
            probeRollback = null
            state = RateState.CONGESTED
            return adjust(next, nowUs, badReason, responseWindow())
        }
        badSinceUs = null; badSamples = 0
        if (localBacklog || nowUs - ingressAtUs < 500_000 && (ingress?.droppedPackets ?: 0) > 0) {
            healthySinceUs = null; networkHealthy = false; state = RateState.OBSERVING; reason = "receiver_observe"
            return null
        }
        val healthy = observed.excessUs < 10_000 && inflation <= 20_000 && lossPercent < 1
        if (!healthy) { healthySinceUs = null; networkHealthy = false; state = RateState.OBSERVING; reason = "network_observe"; return null }
        val since = healthySinceUs ?: nowUs.also { healthySinceUs = it }
        if (nowUs - since < 500_000 || nowUs < warmupUntilUs) return null
        networkHealthy = true; networkCongested = false
        state = RateState.STABLE
        reason = if (queueAgeUs > 30_000 && encodedBitrate > bitrate * 3L / 2) "encoder_response_pending" else "network_healthy"
        val ackVideo = acknowledgedVideo(observed)
        val proven = encodedBitrate >= bitrate * 4L / 5 && ackVideo >= bitrate * 4L / 5
        if (proven) {
            validatedBitrate = maxOf(validatedBitrate, minOf(maximum.toLong(), encodedBitrate, ackVideo).toInt())
            recoveryCeiling = maxOf(recoveryCeiling, minOf(bitrate, validatedBitrate))
            probeRollback = null
        }
        // A persistently overshooting encoder needs a lower production target, while a
        // verified healthy transport retains the budget required to clear queued frames.
        if (ingress != null && queueAgeUs > 20_000 && encodedBitrate > networkBudget * 6L / 5) {
            val since = encoderPressureSinceUs ?: nowUs.also { encoderPressureSinceUs = it }
            if (nowUs - since >= (if (adaptiveTransport) 5_000_000 else 1_500_000) && nowUs >= encoderHoldUntilUs) {
                val next = (bitrate * if (adaptiveTransport) .9 else .85).toInt().coerceAtLeast(minimum)
                encoderHoldUntilUs = nowUs + 3_000_000; encoderPressureSinceUs = null
                if (next < bitrate) {
                    bitrate = next; reason = "encoder_output_pressure"
                    return RateDecision(bitrate, reason, networkBudget, state)
                }
            }
        } else encoderPressureSinceUs = null
        if (tier != null) {
            if (tier.observing || !tier.recoveryAllowed || nowUs - since < 5_000_000 ||
                nowUs < rateRecoveryAfterUs || nowUs < encoderHoldUntilUs) return null
            val next = minOf(tier.ceiling, maximum, (bitrate * 1.05).toInt())
            if (next <= bitrate || nowUs - capacityAtUs !in 0..500_000 || capacityBps < next) return null
            rateRecoveryAfterUs = nowUs + 2_000_000
            if (next <= networkBudget) {
                bitrate = next; reason = "tier_rate_recovery"
                return RateDecision(bitrate, reason, networkBudget, state)
            }
            return adjust(next, nowUs, "tier_rate_recovery", 500_000, allowEncoderIncrease = true)
        }
        if (!proven || nowUs < probeAfterUs || nowUs < encoderHoldUntilUs || bitrate >= recoveryCeiling) return null
        probeRollback = bitrate
        state = RateState.RECOVERING
        return adjust(minOf(recoveryCeiling, (bitrate * 1.25).toInt()), nowUs, "healthy_probe", 500_000, allowEncoderIncrease = true)
    }

    private fun acknowledgedVideo(value: PacketTiming) = (value.acknowledgedBps * 4 / 5 - audioBitrate).coerceAtLeast(0)
    private fun responseWindow() = if (adaptiveTransport) 2_000_000L else maxOf(500_000, (rttUs ?: 0) * 2).coerceAtMost(1_500_000)
    private fun resetEvidence() {
        badSinceUs = null; badSamples = 0; severeSinceUs = null; severeSamples = 0; healthySinceUs = null; deepQueueSinceUs = null
    }
    private fun adjust(target: Int, nowUs: Long, why: String, waitUs: Long, allowEncoderIncrease: Boolean = false): RateDecision? {
        val next = target.coerceIn(minimum, maximum)
        // Transport may retain headroom above a reduced encoder target. A protective cut
        // must not turn that headroom into an encoder increase (5M -> 5.12M on timeout).
        val encoder = (if (allowEncoderIncrease) next else minOf(bitrate, next)).coerceIn(minimum, maximum)
        reason = why
        if (encoder == bitrate && next == networkBudget) return null
        bitrate = encoder; networkBudget = next; adjustedAtUs = nowUs; settleUntilUs = nowUs + waitUs
        confirmedPacing = 0; pacingProbeUntilUs = 0; pacingProbeAfterUs = settleUntilUs
        adaptationReady = false; delayReports.clear(); rttPressureSinceUs = null; resetEvidence()
        receiverBadSinceUs = null; receiverBadSamples = 0; receiverOverflowSamples = 0
        return RateDecision(bitrate, reason, networkBudget, state)
    }
}
