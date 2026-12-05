package com.echo.xcast.wire.transport

import com.echo.xcast.wire.adaptive.LocalOutputDelay
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.VideoLatencyBudget

data class QueuedVideo(val unit: VideoAccessUnit, val epoch: Long, val sequence: Long, val discontinuity: Boolean,
    val deadlineUs: Long = Long.MAX_VALUE)

/** Caller serializes access. Deadline and original arrival age never move with retries/PLI. */
class VideoSampleQueue(private val requestIdr: () -> Unit, private val fatal: () -> Unit,
    private val disconnectOnRecoveryFailure: Boolean = true, private val burstTolerance: Boolean = false,
    private val adaptiveTransport: Boolean = false) {
    var transportBudget = TransportBudget.NORMAL
    private val outputDelay = LocalOutputDelay()
    fun setOutputDelayBudgetUs(additionalUs: Long, nowUs: Long) = outputDelay.update(additionalUs, nowUs)
    private fun additionalFrames(nowUs: Long) = ((outputDelay.value(nowUs) + 7_999) / 8_000).toInt()
    var admissionRejects = 0L
        private set
    private val frames = ArrayDeque<QueuedVideo>()
    private var bytes = 0
    private var waiting = true
    private var epoch = 0L
    private var sequence = 0L
    private var deadline: Long? = null
    private var decoded = false
    private var failedAt: Long? = null
    private var waitingSince: Long? = null
    private var ended = false
    private var firstInEpoch = true
    var drops = 0L
        private set
    private var catchingUp = false
    private var catchUps = 0L
    private var peakFrames = 0
    private var recoveryReason = "startup"
    val needsKeyFrame get() = waiting
    val diagnostic get() = "queued=${frames.size} peakFrames=$peakFrames bytes=$bytes waitingIdr=$waiting epoch=$epoch recovery=${deadline != null} catchUp=$catchingUp catchUps=$catchUps recoveryReason=$recoveryReason decoded=$decoded drops=$drops admissionRejects=$admissionRejects ended=$ended"
    val size get() = frames.size
    val byteSize get() = bytes
    val currentEpoch get() = epoch
    val hasDecoded get() = decoded && !waiting && !ended
    fun ageUs(nowUs: Long) = frames.firstOrNull()?.let { (nowUs - it.unit.receivedUs).coerceAtLeast(0) } ?: 0L

    fun offer(unit: VideoAccessUnit, nowUs: Long) {
        checkAge(nowUs)
        if (ended) return
        if (waiting) {
            if (!unit.keyFrame) { requestIdr(); return }
            waiting = false; waitingSince = null; epoch++; decoded = false; firstInEpoch = true
            deadline = minOf(deadline ?: Long.MAX_VALUE, unit.receivedUs + VideoLatencyBudget.recoveryUs(adaptiveTransport))
            if (!adaptiveTransport) { frames.clear(); bytes = 0 }
        }
        // A periodic large IDR is independently decodable too. Its paced assembly must not be
        // accepted by transport and then rejected solely by the ordinary 100ms sample age cap.
        if (unit.keyFrame && deadline == null && nowUs - unit.receivedUs > 100_000)
            deadline = unit.receivedUs + VideoLatencyBudget.recoveryUs(adaptiveTransport)
        val recovery = deadline != null
        val frameDeadline = frameDeadline(unit)
        if (unit.bytes.size > VideoRtp.MAX_AU || bytes + unit.bytes.size > 8 * 1024 * 1024 ||
            frames.size >= (if (recovery || burstTolerance) VideoLatencyBudget.maxFrames(adaptiveTransport) else 3) + additionalFrames(nowUs) ||
            nowUs >= if (adaptiveTransport) frameDeadline + outputDelay.value(nowUs)
                else unit.receivedUs + (if (recovery) VideoLatencyBudget.RECOVERY_US else normalHardAge() + outputDelay.value(nowUs))) {
            admissionRejects++
            if (burstTolerance) recoverQueued(nowUs, "hard_capacity_or_age", unit) else discontinuity(nowUs)
            return
        }
        frames += QueuedVideo(unit, epoch, sequence++, firstInEpoch, if (adaptiveTransport) frameDeadline else Long.MAX_VALUE)
        firstInEpoch = false
        bytes += unit.bytes.size
        observePressure(nowUs)
    }

    fun peek(nowUs: Long): QueuedVideo? { checkAge(nowUs); return frames.firstOrNull() }
    fun remove(): QueuedVideo = frames.removeFirst().also { bytes -= it.unit.bytes.size }
    fun reportDecoded(streamEpoch: Long, nowUs: Long) {
        if (streamEpoch != epoch || waiting || ended) return
        decoded = true
        checkAge(nowUs)
    }
    fun tick(nowUs: Long) = checkAge(nowUs)
    fun clear() { frames.clear(); bytes = 0; catchingUp = false; ended = true }

    fun discontinuity(nowUs: Long, preservePrefix: Boolean = false) {
        if (ended) return
        if (burstTolerance && waiting && waitingSince != null) { requestIdr(); return }
        drops++
        recoveryReason = "reference_loss"
        if (deadline != null) {
            if (disconnectOnRecoveryFailure && failedAt?.let { nowUs - it <= 2_000_000 } == true) { clear(); fatal(); return }
            failedAt = nowUs
        }
        deadline = if (adaptiveTransport) deadline ?: (nowUs + VideoLatencyBudget.recoveryUs(true)) else null
        waiting = true; decoded = false; catchingUp = false
        if (waitingSince == null) waitingSince = nowUs
        if (!adaptiveTransport || !preservePrefix) { frames.clear(); bytes = 0 }
        requestIdr()
    }

    private fun normalHardAge() = if (adaptiveTransport) transportBudget.receiverUs
        else if (burstTolerance) VideoLatencyBudget.HARD_AGE_US else 100_000L

    private fun frameDeadline(unit: VideoAccessUnit) = unit.admissionDeadlineUs ?: (unit.receivedUs +
        if (unit.keyFrame) VideoLatencyBudget.recoveryUs(adaptiveTransport) else normalHardAge())

    private fun observePressure(nowUs: Long) {
        peakFrames = maxOf(peakFrames, frames.size)
        val pressure = burstTolerance && (frames.size > VideoLatencyBudget.SOFT_FRAMES || ageUs(nowUs) > VideoLatencyBudget.SOFT_AGE_US)
        if (pressure && !catchingUp) catchUps++
        catchingUp = pressure
    }

    /** Only local pressure may retain a known complete suffix. A transport loss never calls this. */
    private fun recoverQueued(nowUs: Long, reason: String, incoming: VideoAccessUnit? = null) {
        val units = frames.map { it.unit } + listOfNotNull(incoming)
        val key = units.indexOfLast { it.keyFrame && nowUs < it.receivedUs + VideoLatencyBudget.recoveryUs(adaptiveTransport) }
        val until = if (key >= 0) deadline ?: (units[key].receivedUs + VideoLatencyBudget.recoveryUs(adaptiveTransport)) else 0L
        val suffix = if (key >= 0) units.subList(key, units.size) else emptyList()
        if (suffix.isNotEmpty() && nowUs < until && suffix.size <= VideoLatencyBudget.maxFrames(adaptiveTransport) &&
            suffix.all { it.bytes.size <= VideoRtp.MAX_AU } && suffix.sumOf { it.bytes.size.toLong() } <= VideoLatencyBudget.MAX_BYTES) {
            frames.clear(); bytes = 0; epoch++; decoded = false; waiting = false; waitingSince = null
            deadline = until; firstInEpoch = false; drops++; recoveryReason = "queued_idr_$reason"
            suffix.forEachIndexed { index, unit ->
                frames += QueuedVideo(unit, epoch, sequence++, index == 0,
                    if (adaptiveTransport) frameDeadline(unit) else Long.MAX_VALUE)
                bytes += unit.bytes.size
            }
            observePressure(nowUs)
        } else {
            discontinuity(nowUs)
            recoveryReason = reason
        }
    }

    private fun checkAge(nowUs: Long) {
        if (ended) return
        if (waitingSince?.let { nowUs - it >= 6_000_000 } == true) {
            if (disconnectOnRecoveryFailure) { clear(); fatal(); return }
            // A live control session may survive an arbitrarily quiet source or UDP outage.
            // Keep no stale frames, request a fresh IDR, and let control/codec failure own teardown.
            waitingSince = nowUs; requestIdr()
        }
        val first = frames.firstOrNull()
        if (adaptiveTransport && waiting) {
            if (first != null && nowUs >= first.deadlineUs + outputDelay.value(nowUs)) { frames.clear(); bytes = 0 }
            if (deadline?.let { nowUs >= it } == true) deadline = null
            return
        }
        if (deadline != null && decoded && frames.size <= 3 + additionalFrames(nowUs) &&
            (first == null || nowUs - first.unit.receivedUs <= 100_000 + outputDelay.value(nowUs))) {
            deadline = null
            // Successful recovery separates failures; only consecutive failed windows terminate.
            failedAt = null
        }
        if (deadline?.let { nowUs >= it } == true || first != null &&
            (if (adaptiveTransport) nowUs >= first.deadlineUs + outputDelay.value(nowUs)
                else deadline == null && nowUs - first.unit.receivedUs > normalHardAge() + outputDelay.value(nowUs))) {
            if (burstTolerance) recoverQueued(nowUs, "hard_deadline") else discontinuity(nowUs)
        }
        observePressure(nowUs)
    }
}
