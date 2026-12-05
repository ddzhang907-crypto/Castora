package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.ReceptionReport
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.transport.unwrapRtp

import kotlin.math.abs

/** Single transport owner; bounded history suppresses duplicates, including retransmissions. */
class RtpReception(private val ssrc: Long, private val clockRate: Int) {
    private val seen = LongArray(8192) { Long.MIN_VALUE }
    private var base: Long? = null
    private var highest = 0L
    private var unique = 0L
    private var received = 0L
    private var previousReceived = 0L
    private var bytes = 0L
    private var previousExpected = 0L
    private var previousUnique = 0L
    private var previousBytes = 0L
    private var transit: Long? = null
    private var timestampAnchor = 0L
    private var jitter = 0.0
    private var sr = 0L
    private var srAt = 0L
    data class Window(val report: ReceptionReport, val expected: Long, val received: Long, val bytes: Long)

    fun receive(sequence: Int, timestamp: Long, size: Int, nowUs: Long): Boolean {
        val extended = if (base == null) sequence.toLong() else unwrapRtp(sequence.toLong(), highest, 16)
        if (base != null && (extended < highest - 8191 || extended > highest + 8192)) return false
        received++
        val index = (extended and 8191).toInt()
        if (seen[index] == extended) return false
        seen[index] = extended
        if (base == null) { base = extended; highest = extended; timestampAnchor = timestamp }
        // A startup reorder may precede the first observed packet.
        if (extended < requireNotNull(base) && previousExpected == 0L) base = extended
        highest = maxOf(highest, extended); unique++; bytes += size
        timestampAnchor = unwrapRtp(timestamp, timestampAnchor, 32)
        val current = nowUs * clockRate / 1_000_000 - timestampAnchor
        transit?.let { jitter += (abs(current - it) - jitter) / 16 }
        transit = current
        return true
    }
    fun senderReport(packet: RtcpPacket.Sender, nowUs: Long) {
        if (packet.ssrc == ssrc) { sr = (packet.ntp ushr 16) and 0xffff_ffffL; srAt = nowUs }
    }
    fun snapshot(nowUs: Long): Window {
        val expected = base?.let { highest - it + 1 } ?: 0L
        val expectedDelta = expected - previousExpected
        val uniqueDelta = unique - previousUnique
        val byteDelta = bytes - previousBytes
        val receivedDelta = received - previousReceived
        val fraction = if (expectedDelta > 0) ((expectedDelta - receivedDelta).coerceAtLeast(0) * 256 / expectedDelta).coerceAtMost(255).toInt() else 0
        previousReceived = received
        previousExpected = expected; previousUnique = unique; previousBytes = bytes
        return Window(ReceptionReport(ssrc, fraction, (expected - received).coerceIn(-8388608, 8388607).toInt(),
            highest and 0xffff_ffffL, jitter.toLong(), sr,
            if (sr == 0L) 0 else (nowUs - srAt).coerceAtLeast(0) * 65536 / 1_000_000), expectedDelta, uniqueDelta, byteDelta)
    }
}

enum class RateState { STARTUP, STABLE, OBSERVING, SETTLING, CONGESTED, RECOVERING, FEEDBACK_HOLD }

data class RateDecision(val bitrate: Int, val reason: String, val networkBudget: Int = bitrate,
    val state: RateState = RateState.STABLE)

interface RateControl {
    val bitrate: Int
    /** Video payload equivalent. MediaPacer adds the audio and wire-overhead allowance. */
    val networkBudget: Int get() = bitrate
    val state: RateState get() = RateState.STABLE
    val reason: String get() = "legacy"
    val networkHealthy: Boolean get() = true
    val networkCongested: Boolean get() = true
    val receiverCongested: Boolean get() = false
    val receiverQueueUs: Long get() = 0
    fun tierPolicy(value: TierRatePolicy) = Unit
    val minimumRttUs: Long? get() = null
    val capacityBps: Long get() = 0
    val capacityAtUs: Long get() = Long.MIN_VALUE
    fun pacingBudget(nowUs: Long, catchingUp: Boolean): Int = networkBudget
    val adaptationReady: Boolean get() = true
    val validatedBitrate: Int get() = bitrate
    val networkExcessUs: Long
    val rttUs: Long?
    val lossPercent: Double
    fun timing(value: PacketTiming, nowUs: Long)
    fun feedback(value: NetworkFeedback, nowUs: Long, rtt: Long?): Boolean
    fun feedbackAgeUs(nowUs: Long): Long
    fun decodeQueueUs(nowUs: Long): Long
    fun tick(nowUs: Long, queueAgeUs: Long, producedFrames: Int, encodedBitrate: Long): RateDecision?
}

/** Deliberately small replaceable controller. Time, statistics and actual production are injected. */
class AdaptiveRateController(private val generation: Long, private val minimum: Int, private val maximum: Int,
    initial: Int, private val startedUs: Long, private val delayBased: Boolean = false) : RateControl {
    override var bitrate = initial.coerceIn(minimum, maximum)
        private set
    private var sequence: Long? = null
    private var lastFeedbackUs = startedUs
    private var lastDecisionUs = startedUs
    private var healthySince: Long? = null
    private var raisedAt = startedUs
    private var highRtt = 0
    private var decodeHigh = 0
    private val reports = ArrayDeque<Pair<Long, NetworkFeedback>>()
    private val rtts = ArrayDeque<Pair<Long, Long>>()
    private var newFeedback = false
    private var newPlayback = false
    private var lastPlaybackUs = 0L
    private var lastDecodeQueueUs = 0L
    private var timing: PacketTiming? = null
    private var timingAt = startedUs
    private var newTiming = false
    private var overuseSince: Long? = null
    private var tierPolicy: TierRatePolicy? = null
    private var handledReductionId = Long.MIN_VALUE
    override fun tierPolicy(value: TierRatePolicy) { tierPolicy = value }
    override fun timing(value: PacketTiming, nowUs: Long) { timing = value; timingAt = nowUs; newTiming = true }
    override val networkExcessUs: Long get() = timing?.excessUs ?: 0
    override var rttUs: Long? = null
        private set
    override fun feedbackAgeUs(nowUs: Long) = (nowUs - lastFeedbackUs).coerceAtLeast(0)
    override fun decodeQueueUs(nowUs: Long) = if (nowUs - lastPlaybackUs <= 1_000_000) lastDecodeQueueUs else 0L
    override val lossPercent: Double get() {
        val expected = reports.sumOf { it.second.videoExpected }
        return if (expected == 0L) 0.0 else (expected - reports.sumOf { it.second.videoReceived }).coerceAtLeast(0) * 100.0 / expected
    }
    override fun feedback(value: NetworkFeedback, nowUs: Long, rtt: Long?): Boolean {
        if (value.generation != generation || value.intervalMs !in 1..2000 ||
            sequence?.let { unwrapRtp(value.sequence, it, 32) <= it } == true) return false
        sequence = sequence?.let { unwrapRtp(value.sequence, it, 32) } ?: value.sequence
        if (nowUs - lastFeedbackUs >= 500_000) { reports.clear(); healthySince = null; highRtt = 0; decodeHigh = 0 }
        lastFeedbackUs = nowUs; newFeedback = true
        reports += nowUs to value
        while (reports.size > 16 || reports.firstOrNull()?.let { nowUs - it.first >= 500_000 } == true) reports.removeFirst()
        if (rtt != null && rtt in 0..2_000_000) {
            rttUs = rtt; rtts += nowUs to rtt
            while (rtts.size > 128 || rtts.firstOrNull()?.let { nowUs - it.first > 10_000_000 } == true) rtts.removeFirst()
            highRtt = if (rtt > rtts.minOf { it.second } + 20_000) highRtt + 1 else 0
        }
        if (value.playbackWindowMs > 0) {
            lastPlaybackUs = nowUs; lastDecodeQueueUs = value.decodeQueueUs
            newPlayback = true
            decodeHigh = if (value.decodeQueueUs > 50_000) decodeHigh + 1 else 0
        }
        return true
    }
    override fun tick(nowUs: Long, queueAgeUs: Long, producedFrames: Int, encodedBitrate: Long): RateDecision? {
        if (nowUs - lastDecisionUs < if (delayBased) 100_000 else 200_000) return null
        lastDecisionUs = nowUs
        if (nowUs - lastFeedbackUs >= 1_000_000 || delayBased && nowUs - timingAt >= 1_000_000 && producedFrames >= 8) {
            healthySince = null
            return change(minimum, "feedback_timeout")
        }
        val tier = tierPolicy
        if (tier != null && tier.reductionId > handledReductionId && producedFrames >= 8 && nowUs - startedUs >= 1_500_000) {
            handledReductionId = tier.reductionId
            return change((bitrate * .85).toInt().coerceAtLeast(minimum), "continuity_rate_cut")
        }
        val expected = reports.sumOf { it.second.videoExpected }
        val received = reports.sumOf { it.second.videoReceived }
        val loss = expected > 0 && (expected - received).coerceAtLeast(0).toDouble() / expected > .03
        val observed = timing?.takeIf { nowUs - timingAt < 500_000 && it.samples >= 5 }
        val carryingVideo = producedFrames >= 8 && encodedBitrate >= bitrate / 2
        val rising = observed != null && carryingVideo && nowUs - startedUs >= 500_000 &&
            (observed.trend > .015 && observed.excessUs > 5_000 || observed.excessUs > 30_000)
        val overuseAt = if (rising) overuseSince ?: nowUs.also { overuseSince = it } else null.also { overuseSince = null }
        val delayed = newTiming && overuseAt != null && nowUs - overuseAt >= 100_000
        val network = queueAgeUs > 30_000 || if (delayBased) delayed || newFeedback &&
            (carryingVideo && highRtt >= 2 || loss && (observed == null || observed.excessUs > 10_000 || lossPercent > 10))
            else newFeedback && (loss || highRtt >= 2)
        val decoder = newPlayback && decodeHigh >= 2 && producedFrames >= 8
        newFeedback = false; newPlayback = false; newTiming = false
        if (network || decoder) {
            healthySince = null
            if (tier?.observing == true && lossPercent <= 10 && queueAgeUs <= 120_000) return null
            val throughput = observed?.acknowledgedBps?.takeIf { it > 0 }
            val reduction = if (delayBased && network && throughput != null && encodedBitrate > bitrate / 2)
                minOf((bitrate * .85).toLong(), (throughput * .85).toLong()).coerceAtLeast((bitrate * .75).toLong()).toInt()
                else (bitrate * .75).toInt()
            return change(reduction.coerceAtLeast(minimum), if (network) if (delayBased) "delay_trend" else "network" else "decoder_backlog")
        }
        // A static scene can repeat frames; require actual encoded work as well as frame cadence.
        if (nowUs - lastFeedbackUs >= 500_000 || producedFrames < 8 || encodedBitrate < bitrate / 2) {
            healthySince = null; return null
        }
        val since = healthySince ?: nowUs.also { healthySince = it }
        if (tier != null) {
            if (!tier.observing && tier.recoveryAllowed && nowUs - since >= 5_000_000 && nowUs - raisedAt >= 2_000_000) {
                raisedAt = nowUs
                return change(minOf(tier.ceiling, maximum, (bitrate * 1.05).toInt()), "tier_rate_recovery")
            }
            return null
        }
        if (nowUs - since >= 2_000_000 && nowUs - raisedAt >= 1_000_000) {
            raisedAt = nowUs
            return change((bitrate + if (delayBased) maxOf(100_000, bitrate / 12) else minOf(bitrate / 20, 100_000)).coerceAtMost(maximum), "healthy_probe")
        }
        return null
    }
    private fun change(target: Int, reason: String): RateDecision? {
        if (target == bitrate) return null
        bitrate = target; return RateDecision(target, reason)
    }
}

/** At most one retry, original bytes/sequence/SSRC, absolute deadlines and independent byte/time caps. */
class RetransmissionCache {
    private data class Entry(val bytes: ByteArray, val sentUs: Long, val deadlineUs: Long, val maxAgeUs: Long, var retried: Boolean = false)
    private val packets = LinkedHashMap<Int, Entry>()
    var byteSize = 0
        private set
    val size get() = packets.size
    private var lastSweepUs = Long.MIN_VALUE / 2
    fun put(sequence: Int, bytes: ByteArray, nowUs: Long, deadlineUs: Long, maxAgeUs: Long = 150_000) {
        require(bytes.size in 1..1200 && sequence in 0..65535)
        expire(nowUs)
        packets.remove(sequence)?.let { byteSize -= it.bytes.size }
        while (byteSize + bytes.size > 4 * 1024 * 1024 || packets.size >= 8192) removeFirst()
        packets[sequence] = Entry(bytes.copyOf(), nowUs, deadlineUs, maxAgeUs.coerceIn(1, VideoLatencyBudget.SCENE_REPAIR_US)); byteSize += bytes.size
    }
    fun take(sequence: Int, nowUs: Long, roundTripUs: Long): ByteArray? {
        expire(nowUs)
        val item = packets[sequence] ?: return null
        if (item.retried || nowUs - item.sentUs >= item.maxAgeUs || nowUs + roundTripUs.coerceAtLeast(0) / 2 + 1000 >= item.deadlineUs) return null
        item.retried = true; return item.bytes
    }
    fun expire(nowUs: Long) {
        if (nowUs - lastSweepUs < 5_000) return
        lastSweepUs = nowUs
        val iterator = packets.values.iterator()
        while (iterator.hasNext()) {
            val e = iterator.next()
            if (nowUs - e.sentUs >= e.maxAgeUs || nowUs >= e.deadlineUs) { byteSize -= e.bytes.size; iterator.remove() }
        }
    }
    private fun removeFirst() { packets.remove(packets.keys.first())?.let { byteSize -= it.bytes.size } }
}

/** Shared wire budget. Only 5ms of idle credit: a key frame cannot dump 50ms into the receiver. */
class MediaPacer(videoBitrate: Int, private val audioBitrate: Int) {
    var bitrate = (videoBitrate.toLong() + audioBitrate) * 5 / 4
        private set
    private var nextUs = Long.MIN_VALUE / 2
    fun update(videoBitrate: Int) { bitrate = (videoBitrate.toLong() + audioBitrate) * 5 / 4 }
    fun waitUs(nowUs: Long) = (nextUs - nowUs).coerceAtLeast(0)
    /** Include packet headers, audio reserve and existing debt before admitting an entire AU. */
    fun completionUs(payloadBytes: Int, packets: Int, nowUs: Long): Long {
        val videoRate = (bitrate - audioBitrate).coerceAtLeast(1)
        return maxOf(nowUs, maxOf(nextUs, nowUs - 5_000) + (payloadBytes.toLong() + packets * 42L) * 8_000_000 / videoRate)
    }
    fun wireCompletionUs(wireBytes: Int, nowUs: Long): Long =
        maxOf(nowUs, maxOf(nextUs, nowUs - 5_000) + wireBytes.toLong() * 8_000_000 / (bitrate - audioBitrate).coerceAtLeast(1))
    fun sent(datagramBytes: Int, nowUs: Long) { nextUs = maxOf(nextUs, nowUs - 5_000) + (datagramBytes + 28) * 8_000_000L / bitrate }
}

/** Each AU keeps its send ceiling; negotiated recovery also bounds the dependent frame chain. */
object FrameSendBudget {
    fun admit(enqueuedUs: Long, nowUs: Long, completionUs: Long, keyFrame: Boolean,
        burstTolerance: Boolean = false, recoveryDeadlineUs: Long? = null,
        transport: TransportBudget? = null, jitterUs: Long = 0): Long? {
        if (burstTolerance) {
            // P frames queued behind a large IDR share the original fixed recovery end.
            // Receiver age starts at first arrival, not at the sender's encoder enqueue.
            val ageDeadline = recoveryDeadlineUs ?: (enqueuedUs + when {
                transport == null -> VideoLatencyBudget.HARD_AGE_US
                keyFrame -> VideoLatencyBudget.SCENE_RECOVERY_US
                else -> transport.receiverUs
            })
            val assemblyDeadline = nowUs + if (keyFrame) {
                if (transport != null) VideoLatencyBudget.SCENE_KEY_SEND_US else VideoLatencyBudget.KEY_SEND_US
            } else transport?.sendUs(jitterUs) ?: VideoLatencyBudget.NORMAL_SEND_US
            val deadline = minOf(ageDeadline, assemblyDeadline)
            val reserve = if (transport != null) VideoLatencyBudget.SCENE_COMPLETION_RESERVE_US else VideoLatencyBudget.COMPLETION_RESERVE_US
            return deadline.takeIf { completionUs <= it - reserve }
        }
        val ageLimit = if (keyFrame) 300_000L else 180_000L
        val assemblyLimit = if (keyFrame) 350_000L else 75_000L
        // Leave room for wake-up jitter/audio without aborting as soon as a queue deadline passes.
        if (completionUs > enqueuedUs + ageLimit || completionUs > nowUs + assemblyLimit - 20_000) return null
        return minOf(enqueuedUs + ageLimit + 20_000, nowUs + assemblyLimit)
    }
}

/** Token bucket for periodic RTCP. Allocate 1% to sender SR, 4% to receiver feedback. */
class FeedbackBudget(private val fraction: Double, private val initialBitrate: Int) {
    private var atUs: Long? = null
    private var tokens = 0.0
    fun allow(bytes: Int, nowUs: Long, bitrate: Int = initialBitrate, urgent: Boolean = false): Boolean {
        val rate = bitrate * fraction / 8
        val at = atUs
        tokens = if (at == null) 300.0 else minOf(maxOf(300.0, rate / 2), tokens + (nowUs - at).coerceAtLeast(0) * rate / 1_000_000)
        atUs = nowUs
        val cost = bytes + 28
        // Keep a small reserve for compound PLI/NACK; never borrow from future bandwidth.
        if (tokens < cost + if (urgent) 0 else 100) return false
        tokens -= cost; return true
    }
}

/** Repeated failed IDR windows must not hide congestion by continually clearing the send queue. */
class RecoveryPressure {
    var total = 0L
        private set
    private val failures = ArrayDeque<Long>()
    fun failed(nowUs: Long) {
        total++
        while (failures.firstOrNull()?.let { nowUs - it > 2_000_000 } == true) failures.removeFirst()
        failures.addLast(nowUs)
        while (failures.size > 3) failures.removeFirst()
    }
    fun healthy() = failures.clear()
    fun active(nowUs: Long): Boolean = failures.size >= 3 && nowUs - failures.last() in 0..2_000_000
}

/** Detection is separate from codec API success. Session owner enforces the one-rebuild limit. */
class EncoderResponseMonitor(private val tolerateBursts: Boolean = false) {
    private var badSince: Long? = null
    private var previousTarget: Int? = null
    private var refreshedAtUs: Long? = null
    var refreshRecommended = false
        private set
    fun unresponsive(nowUs: Long, target: Int, actual: Long, queueAgeUs: Long): Boolean {
        refreshRecommended = false
        if (target != previousTarget) { badSince = null; refreshedAtUs = null; previousTarget = target }
        if (actual <= target * 3L / 2 || queueAgeUs <= 30_000) { badSince = null; refreshedAtUs = null; return false }
        val since = badSince ?: nowUs.also { badSince = it }
        val duration = nowUs - since
        if (tolerateBursts && refreshedAtUs == null && duration >= 2_000_000) {
            // Reassert the existing target before replacing a working codec. Short scene
            // bursts and their one-second measurement tail can recover without a rebuild.
            refreshedAtUs = nowUs; refreshRecommended = true
        }
        return if (tolerateBursts) duration >= 5_000_000 && refreshedAtUs?.let { nowUs - it >= 3_000_000 } == true
            else duration >= 2_000_000
    }
}
