package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.MediaSelection

/** Slow, bounded policy. Packet/sample hot paths do not allocate history entries. */
class AdaptiveVideoTier(private val tiers: List<MediaSelection>, nowUs: Long,
    private val session: TierSession = TierSession(), initial: VideoTierSpec? = null) {
    var index = initial?.let { spec -> tiers.indexOfFirst { requireNotNull(it.tier).ordinal >= spec.ordinal }.takeIf { it >= 0 } }
        ?: if (initial != null) tiers.lastIndex else 0
        private set
    var pending: TierDecision? = null
        private set
    var observationStartedUs: Long? = null
        private set
    var ratePolicy = TierRatePolicy(ceiling = tiers.getOrNull(index)?.bitrate ?: Int.MAX_VALUE)
        private set
    private class Bucket {
        var second = Long.MIN_VALUE
        var validUs = 0L; var lossUs = 0L; var pressureUs = 0L; var lowUs = 0L
        var expected = 0L; var received = 0L; var damaged = false; var stalled = false
        var impairedUs = 0L
        var capacity = 0L
        var senderValidUs = 0L; var senderHighUs = 0L; var senderAgeSum = 0L
        // Diagnostic attribution only; these fields never participate in policy decisions.
        var damageSources = 0
        var decodePressureUs = 0L; var receivePressureUs = 0L; var encoderPressureUs = 0L
        val bad get() = stalled || impairedUs >= 500_000 || lossUs >= 500_000 || pressureUs >= 500_000
        fun reset(value: Long) {
            second = value; validUs = 0; lossUs = 0; pressureUs = 0; lowUs = 0
            expected = 0; received = 0; damaged = false; stalled = false; capacity = 0
            damageSources = 0; decodePressureUs = 0; receivePressureUs = 0; encoderPressureUs = 0
            impairedUs = 0
            senderValidUs = 0; senderHighUs = 0; senderAgeSum = 0
        }
    }
    private val buckets = Array(12) { Bucket() }
    private val recentRecovery = LongArray(10)
    private val recoveryStamp = LongArray(10) { Long.MIN_VALUE }
    private var lastChangeUs = nowUs
    private var warmupUntilUs = nowUs + 3_000_000
    private var lastSampleUs = nowUs - 100_000
    private var previous: MediaLoad? = null
    private var lastRateCutUs = Long.MIN_VALUE
    private var stalledPlaybackUs = 0L
    private var healthySinceUs: Long? = null
    private var cleanSinceUs: Long? = null
    private var reductionId = Long.MIN_VALUE
    private var trialFrom: Int? = null
    private var trialUntilUs = 0L
    private var lastDamageUs = Long.MIN_VALUE / 2
    private var constrainNetwork = false
    private var senderWatchUs: Long? = null
    private var senderClearUs: Long? = null
    private var senderValidAtUs = Long.MIN_VALUE / 2
    private var senderHigh10Us = 0L
    private var senderValid10Us = 0L
    private var senderRecentAgeUs = 0L
    private var senderPreviousAgeUs = 0L

    @Synchronized fun applied(decision: TierDecision, nowUs: Long) {
        if (pending != decision) return
        val old = index
        index = decision.index; pending = null; lastChangeUs = nowUs
        if (index < old) { trialFrom = old; trialUntilUs = nowUs + 10_000_000 }
        else { session.lastDownUs = nowUs; trialFrom = null }
        clearWindows(nowUs)
    }

    private fun clearWindows(nowUs: Long) {
        clearSenderBacklog()
        buckets.forEach { it.reset(Long.MIN_VALUE) }; recentRecovery.fill(0); recoveryStamp.fill(Long.MIN_VALUE)
        observationStartedUs = null; reductionId = Long.MIN_VALUE; healthySinceUs = null; cleanSinceUs = null
        warmupUntilUs = nowUs + 3_000_000; stalledPlaybackUs = 0
        lastDamageUs = Long.MIN_VALUE / 2; constrainNetwork = false
        ratePolicy = TierRatePolicy(ceiling = tiers[index].bitrate)
    }

    private fun bucket(second: Long): Bucket = buckets[Math.floorMod(second, buckets.size.toLong()).toInt()].also {
        if (it.second != second) it.reset(second)
    }
    private inline fun count(now: Long, seconds: Int, predicate: (Bucket) -> Boolean): Int {
        val end = now / 1_000_000
        var result = 0
        for (b in buckets) if (b.second in (end - seconds + 1)..end && predicate(b)) result++
        return result
    }
    private fun beginObservation(now: Long, requestReduction: Boolean, networkPressure: Boolean = false) {
        if (observationStartedUs != null) return
        observationStartedUs = now
        if (requestReduction) { reductionId = now; constrainNetwork = networkPressure }
    }

    private fun clearObservation() {
        observationStartedUs = null; reductionId = Long.MIN_VALUE; constrainNetwork = false
        stalledPlaybackUs = 0; lastDamageUs = Long.MIN_VALUE / 2
        for (b in buckets) {
            b.lossUs = 0; b.pressureUs = 0; b.lowUs = 0; b.impairedUs = 0
            b.expected = 0; b.received = 0; b.stalled = false
            b.damaged = false; b.damageSources = 0
            b.decodePressureUs = 0; b.receivePressureUs = 0; b.encoderPressureUs = 0
        }
    }

    private fun clearSenderBacklog() {
        if (senderWatchUs != null) buckets.forEach { it.senderValidUs = 0; it.senderHighUs = 0; it.senderAgeSum = 0 }
        senderWatchUs = null; senderClearUs = null; senderValidAtUs = Long.MIN_VALUE / 2
        senderHigh10Us = 0; senderValid10Us = 0; senderRecentAgeUs = 0; senderPreviousAgeUs = 0
    }

    /** Latency fallback independent of packet loss and the encoder's quality floor. */
    private fun senderBacklogged(load: MediaLoad, elapsed: Long, active: Boolean): Boolean {
        val now = load.sampledAtUs
        if (!active) { clearSenderBacklog(); return false }
        if (now - senderValidAtUs > 1_000_000) clearSenderBacklog()
        if (load.feedbackAgeUs >= 500_000) return false
        senderValidAtUs = now
        if (load.queueAgeUs <= 100_000) {
            if (senderClearUs == null) senderClearUs = now
            if (now - requireNotNull(senderClearUs) >= 1_000_000) clearSenderBacklog()
            return false
        }
        senderClearUs = null
        if (senderWatchUs == null) {
            if (load.queueAgeUs < 500_000) return false
            senderWatchUs = now
        }
        val second = now / 1_000_000
        bucket(second).let {
            it.senderValidUs += elapsed
            it.senderAgeSum += load.queueAgeUs * elapsed
            if (load.queueAgeUs >= 500_000) it.senderHighUs += elapsed
        }
        senderHigh10Us = 0; senderValid10Us = 0
        for (b in buckets) if (b.second in (second - 9)..second) {
            senderHigh10Us += b.senderHighUs; senderValid10Us += b.senderValidUs
        }
        val recent = buckets.firstOrNull { it.second == second - 1 && it.senderValidUs >= 500_000 }
        val previous = buckets.firstOrNull { it.second == second - 2 && it.senderValidUs >= 500_000 }
        senderRecentAgeUs = recent?.let { it.senderAgeSum / it.senderValidUs } ?: 0
        senderPreviousAgeUs = previous?.let { it.senderAgeSum / it.senderValidUs } ?: 0
        // Compare complete seconds as well as the current queue. A burst already draining
        // by more than 100ms/s gets time to recover instead of an immediate track change.
        return now - requireNotNull(senderWatchUs) >= 10_000_000 &&
            senderValid10Us >= 8_000_000 && senderHigh10Us >= 8_000_000 && load.queueAgeUs >= 500_000 &&
            recent != null && previous != null && senderRecentAgeUs >= senderPreviousAgeUs - 100_000 &&
            load.queueAgeUs >= senderRecentAgeUs - 100_000
    }

    @Synchronized fun observe(load: MediaLoad): TierDecision? {
        if (tiers.isEmpty()) return null
        val now = load.sampledAtUs
        if (now - lastSampleUs < 100_000) return null
        val elapsed = (now - lastSampleUs).coerceAtMost(100_000)
        val discontinuous = now - lastSampleUs > 500_000
        lastSampleUs = now
        val old = previous; previous = load
        val serialChanged = old == null || old.feedbackSerial != load.feedbackSerial
        val newPlayback = old != null && old.playbackSerial != load.playbackSerial && load.playbackWindowMs > 0
        val decoded = old == null || load.decodedFrames > old.decodedFrames
        val recoveryDelta = old?.let { (load.chainRecoveries - it.chainRecoveries).coerceAtLeast(0) } ?: 0
        val damaged = old != null && (load.admissionRejects > old.admissionRejects || load.expiredFrames > old.expiredFrames || recoveryDelta > 0)
        val producing = load.producedFrames >= minOf(8, tiers[index].encoder.fps) && load.encodedBitrate >= 100_000
        if (decoded || !producing || !load.playbackFresh || discontinuous) stalledPlaybackUs = 0
        val fresh = load.feedbackAgeUs < 500_000
        val warmup = now < warmupUntilUs || load.startup
        if (discontinuous || !producing || load.feedbackAgeUs >= 1_000_000) clearObservation()
        val senderDelay = senderBacklogged(load, elapsed,
            !warmup && pending == null && producing && load.adaptationReady && !discontinuous)
        if (load.rateReducedAtUs > lastRateCutUs) {
            lastRateCutUs = load.rateReducedAtUs
            if (!warmup && pending == null) beginObservation(now, false)
        }
        if (warmup || pending != null || !fresh) {
            healthySinceUs = null; cleanSinceUs = null; stalledPlaybackUs = 0
            ratePolicy = TierRatePolicy(observationStartedUs != null || pending != null, reductionId, false, tiers[index].bitrate, constrainNetwork)
            return null
        }
        val second = now / 1_000_000
        val b = bucket(second)
        b.validUs += elapsed
        if (serialChanged && old != null) {
            b.expected += (load.expectedPackets - old.expectedPackets).coerceAtLeast(0)
            b.received += (load.receivedPackets - old.receivedPackets).coerceAtLeast(0)
        }
        var expected = 0L; var received = 0L
        for (entry in buckets) if (entry.second in (second - 1)..second) { expected += entry.expected; received += entry.received }
        val packetLoss = expected >= 100 && (expected - received).coerceAtLeast(0) * 100 > expected * 5
        if (packetLoss && producing) b.lossUs += elapsed
        else if (!packetLoss && b.lossUs < 500_000) b.lossUs = 0
        b.damaged = b.damaged || damaged
        if (damaged) lastDamageUs = now
        if (old != null) {
            if (load.admissionRejects > old.admissionRejects) b.damageSources = b.damageSources or 1
            if (load.expiredFrames > old.expiredFrames) b.damageSources = b.damageSources or 2
            if (recoveryDelta > 0) b.damageSources = b.damageSources or 4
        }
        // XCST arrives about every 200ms, but renderer statistics only every 500ms.
        // A zero playback window means unknown, not a decoder that produced zero frames.
        if (newPlayback && !decoded && producing && load.playbackFresh)
            stalledPlaybackUs += load.playbackWindowMs.coerceAtMost(1000) * 1000
        b.stalled = b.stalled || newPlayback && stalledPlaybackUs >= 1_000_000
        // A repaired event alone is not a bad second. Require measured loss of playback
        // continuity as well; successful IDRs and catch-up cannot become emergency failures.
        if (newPlayback && producing && load.playbackFresh && now - lastDamageUs < 1_000_000) {
            val windowMs = load.playbackWindowMs.coerceAtMost(1000)
            val expectedFrames = load.producedFrames * windowMs / 1000
            val decodedDelta = (load.decodedFrames - old.decodedFrames).coerceAtLeast(0)
            if (expectedFrames >= 4 && decodedDelta * 100 < expectedFrames * 60)
                b.impairedUs += windowMs * 1000
        }
        if (producing && (load.decodeQueueUs > 200_000 || load.receiverQueueUs > 100_000 || load.encoderUnresponsive)) b.pressureUs += elapsed
        if (producing) {
            if (load.decodeQueueUs > 200_000) b.decodePressureUs += elapsed
            if (load.receiverQueueUs > 100_000) b.receivePressureUs += elapsed
            if (load.encoderUnresponsive) b.encoderPressureUs += elapsed
        }
        val budget = minOf(load.targetBitrate, load.networkBudget)
        val floor = VideoTiers.qualityFloor(tiers[index])
        if (producing && budget < floor) b.lowUs += elapsed
        if (load.capacityAtUs > Long.MIN_VALUE && now - load.capacityAtUs in 0..500_000)
            bucket(load.capacityAtUs / 1_000_000).let { it.capacity = maxOf(it.capacity, load.capacityBps) }
        val recoveryTick = now / 100_000
        val recoverySlot = (recoveryTick % 10).toInt()
        recoveryStamp[recoverySlot] = recoveryTick; recentRecovery[recoverySlot] = recoveryDelta
        val emergency = producing && load.playbackFresh && stalledPlaybackUs >= 2_000_000
        var lowUs = 0L
        for (entry in buckets) if (entry.second in (second - 9)..second) lowUs += entry.lowUs
        val bad10 = count(now, 10) { it.bad }
        val bad5 = count(now, 5) { it.bad }
        val valid10 = count(now, 10) { it.validUs >= 500_000 }
        val continuousBad = count(now, 3) { it.bad } >= 2
        val currentProblem = producing && (packetLoss || stalledPlaybackUs >= 1_000_000 || b.impairedUs >= 500_000 ||
            load.decodeQueueUs > 200_000 || load.receiverQueueUs > 100_000 || load.encoderUnresponsive)
        val currentlyClean = !damaged && !currentProblem && load.queueAgeUs < 500_000
        if (!currentlyClean || discontinuous) cleanSinceUs = null
        else if (cleanSinceUs == null) cleanSinceUs = now
        if (observationStartedUs != null && cleanSinceUs?.let { now - it >= 1_000_000 } == true) clearObservation()
        if (observationStartedUs == null && currentProblem) beginObservation(now, false)
        val observed = observationStartedUs?.let { now - it >= 10_000_000 && valid10 >= 8 && bad10 >= 8 && bad5 >= 4 && currentProblem } == true
        val early = senderDelay
        val trial = trialFrom
        if (trial != null && (early || continuousBad || observed))
            return change(trial, budget, now, "upgrade_rollback", load)
        if (trial != null && now >= trialUntilUs) {
            if (valid10 < 8 || bad5 > 0 || budget < floor) return change(trial, budget, now, "upgrade_unconfirmed", load)
            trialFrom = null
        }
        if (index < tiers.lastIndex && (early || observed) && now - lastChangeUs >= 3_000_000)
            return change(index + 1, budget, now,
                "${if (emergency && observed) "playback_stalled" else if (lowUs >= 8_000_000 && observed) "quality_floor" else if (senderDelay) "sender_queue_persistent" else "continuity_after_rate_cut"} badSeconds=$bad10 validSeconds=$valid10 floor=$floor", load)
        if (observationStartedUs?.let { now - it >= 5_000_000 } == true && bad5 >= 4 && currentProblem &&
            (reductionId == Long.MIN_VALUE || index == tiers.lastIndex && now - reductionId >= 10_000_000)) {
            reductionId = now; constrainNetwork = load.networkCongested || load.receiverCongested
        }
        val healthy = load.healthAvailable && load.networkHealthy && load.playbackFresh && !load.rateSettling &&
            producing && !discontinuous && currentlyClean && bad10 == 0 && load.lossPercent < .1 &&
            load.networkExcessUs < 10_000 && load.jitterUs < 10_000 &&
            load.rttUs != null && load.minimumRttUs != null && load.rttUs <= load.minimumRttUs + 10_000 &&
            load.queueAgeUs < 10_000 && load.receiverQueueUs < 10_000 && load.decodeQueueUs < 20_000
        if (!healthy) healthySinceUs = null else if (healthySinceUs == null) healthySinceUs = now
        ratePolicy = TierRatePolicy(observationStartedUs != null, reductionId,
            observationStartedUs == null && cleanSinceUs?.let { now - it >= 5_000_000 } == true, tiers[index].bitrate, constrainNetwork)
        if (index > 0 && !session.upgradeUsed && pending == null && observationStartedUs == null &&
            session.lastDownUs != Long.MIN_VALUE && now - session.lastDownUs >= 60_000_000 &&
            healthySinceUs?.let { now - it >= 60_000_000 } == true && session.downCapacityBps > 0) {
            val required = maxOf(tiers[index - 1].bitrate * 3L / 2, session.downCapacityBps * 3 / 2)
            if (count(now, 10) { it.capacity >= required } >= 5) {
                session.upgradeUsed = true
                return change(index - 1, tiers[index - 1].bitrate, now, "verified_upgrade_once", load)
            }
        }
        return null
    }

    private fun change(next: Int, budget: Int, now: Long, reason: String, load: MediaLoad): TierDecision {
        val tier = tiers[next]
        if (next > index) session.downCapacityBps = load.capacityBps.takeIf { now - load.capacityAtUs in 0..500_000 } ?: 0
        val bitrate = minOf(tier.bitrate, budget).coerceIn(maxOf(tier.encoder.minBitrate, tier.decoder.minBitrate),
            minOf(tier.encoder.maxBitrate, tier.decoder.maxBitrate))
        return TierDecision(next, bitrate, "$reason ${decisionEvidence(now, load)}").also {
            pending = it; ratePolicy = TierRatePolicy(observing = true, ceiling = tier.bitrate)
        }
    }

    /** Constructed only on a tier decision, never per packet/frame or on each observation. */
    private fun decisionEvidence(now: Long, load: MediaLoad): String {
        val second = now / 1_000_000
        val tick = now / 100_000
        var recoveries = 0L; var lowUs = 0L; var expected = 0L; var received = 0L
        for (i in recentRecovery.indices) if (recoveryStamp[i] in (tick - 9)..tick) recoveries += recentRecovery[i]
        for (b in buckets) {
            if (b.second in (second - 9)..second) lowUs += b.lowUs
            if (b.second in (second - 1)..second) { expected += b.expected; received += b.received }
        }
        return "from=${tiers[index].tier} sampleUs=$now watchMs=${observationStartedUs?.let { (now - it) / 1000 } ?: -1} " +
            "changeAgeMs=${(now - lastChangeUs) / 1000} low10Ms=${lowUs / 1000} recovery1s=$recoveries stalledMs=${stalledPlaybackUs / 1000} " +
            "senderWatchMs=${senderWatchUs?.let { (now - it) / 1000 } ?: -1} senderHigh10Ms=${senderHigh10Us / 1000} " +
            "senderValid10Ms=${senderValid10Us / 1000} senderRecentMeanUs=$senderRecentAgeUs senderPreviousMeanUs=$senderPreviousAgeUs " +
            "bad3=${count(now, 3) { it.bad }} bad5=${count(now, 5) { it.bad }} " +
            "badSources10[admission=${count(now, 10) { it.damageSources and 1 != 0 }},expired=${count(now, 10) { it.damageSources and 2 != 0 }}," +
            "recovery=${count(now, 10) { it.damageSources and 4 != 0 }},loss=${count(now, 10) { it.lossUs >= 500_000 }}," +
            "stall=${count(now, 10) { it.stalled }},impaired=${count(now, 10) { it.impairedUs >= 500_000 }},pressure=${count(now, 10) { it.pressureUs >= 500_000 }}," +
            "decode=${count(now, 10) { it.decodePressureUs >= 500_000 }},receive=${count(now, 10) { it.receivePressureUs >= 500_000 }}," +
            "encoder=${count(now, 10) { it.encoderPressureUs >= 500_000 }}] " +
            "expected2=$expected received2=$received load=$load"
    }
}
