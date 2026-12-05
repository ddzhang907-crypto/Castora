package com.echo.xcast.realtime.container

import com.echo.xcast.realtime.diagnostics.VideoStartupDiagnostics

import com.echo.xcast.api.ContainerReceivePolicy as Budget
import com.echo.xcast.api.SampleInfo
import java.util.ArrayDeque

/** Caller holds the track lock. Like XCast, loss preserves complete pre-gap frames;
 * only local pressure may restart from a complete queued IDR. Arrival times never move.
 */
internal class ContainerVideoQueue(
    private val nowUs: () -> Long,
    private val recovery: (Boolean) -> Unit,
    private val diagnostics: VideoStartupDiagnostics,
    private val diagnostic: (String) -> Unit,
    private val delayUs: () -> Long,
    initiallyRequested: Boolean,
) {
    data class Frame(val bytes: ByteArray, val info: SampleInfo, val deadlineUs: Long)
    private val frames = ArrayDeque<Frame>()
    var epoch = 1L; private set
    private var sequence = 0L
    private var bytes = 0
    private var waiting = true
    private var requesting = initiallyRequested
    private var deadline: Long? = null
    private var decoded = false
    private var recoveryAt = nowUs()
    private var nextReportUs = 0L
    private var nextRecoveryReportUs = 0L
    private var peakFrames = 0
    private var recoveries = 0L
    private fun limit() = Budget.VIDEO_SAMPLES + ((delayUs() + 7_999) / 8_000).toInt()

    private fun trace(reason: String, reset: Boolean, incoming: Frame? = null, action: String? = null) {
        diagnostics.queue(reason, reset, frames.firstOrNull { it.info.keyFrame }?.info?.sequence, action) {
            "epoch=$epoch queued=${frames.size} bytes=$bytes peakFrames=$peakFrames " +
                "oldestAgeUs=${frames.peekFirst()?.let { nowUs() - it.info.receivedTimeUs } ?: -1} " +
                "queuedIdrs=${frames.filter { it.info.keyFrame }.map { it.info.sequence }} " +
                "incomingAgeUs=${incoming?.let { nowUs() - it.info.receivedTimeUs } ?: -1} " +
                "waitingIdr=$waiting deadlineUs=$deadline recoveries=$recoveries"
        }
    }

    fun reset(reason: String) {
        trace(reason, true)
        frames.clear(); bytes = 0; epoch++; waiting = true; decoded = false; deadline = null; recoveryAt = nowUs()
    }

    fun discontinuity(reason: String, preservePrefix: Boolean) {
        trace(reason, !preservePrefix && (!waiting || !requesting), action = if (preservePrefix) "preserve_prefix" else null)
        if (!waiting) { epoch++; recoveries++; recoveryAt = nowUs() }
        waiting = true; decoded = false
        if (!preservePrefix) { frames.clear(); bytes = 0 }
        if (!requesting) { requesting = true; recovery(true) }
    }

    fun offer(data: ByteArray, info: SampleInfo) {
        checkAge()
        if (waiting && !info.keyFrame) { discontinuity("WAITING_FOR_IDR", true); return }
        val frame = Frame(data, info, info.receivedTimeUs + if (info.keyFrame) Budget.RECOVERY_US else Budget.VIDEO_AGE_US)
        if (nowUs() >= frame.deadlineUs + delayUs()) {
            // A rejected incoming reference is after the complete queued prefix.
            trace("INCOMING_AGE", false, frame)
            discontinuity("INCOMING_AGE", true)
            return
        }
        if (waiting || info.keyFrame && deadline == null && nowUs() - info.receivedTimeUs > Budget.SOFT_AGE_US) {
            deadline = minOf(deadline ?: Long.MAX_VALUE, info.receivedTimeUs + Budget.RECOVERY_US)
        }
        if (frames.size >= limit() || bytes + data.size > Budget.QUEUE_BYTES) {
            recoverLocal(if (frames.size >= limit()) "SAMPLE_CAPACITY" else "BYTE_CAPACITY", frame)
            return
        }
        val first = waiting
        waiting = false
        acceptRecovery()
        val accepted = frame.copy(info = info.copy(streamEpoch = epoch, sequence = ++sequence, discontinuity = first))
        frames.addLast(accepted); bytes += data.size
        peakFrames = maxOf(peakFrames, frames.size)
        if (info.keyFrame) diagnostics.idr("queued", accepted.info)
        observePressure()
    }

    private fun acceptRecovery() {
        if (requesting) {
            requesting = false; recovery(false)
            val elapsed = nowUs() - recoveryAt
            if (nowUs() >= nextRecoveryReportUs || elapsed >= 1_000_000) {
                nextRecoveryReportUs = nowUs() + 30_000_000
                diagnostic("video valid IDR recoveryUs=$elapsed epoch=$epoch recoveries=$recoveries")
            }
        }
    }

    private fun recoverLocal(reason: String, incoming: Frame? = null) {
        trace(reason, true, incoming)
        val candidates = frames.toList() + listOfNotNull(incoming)
        val key = candidates.indexOfLast { it.info.keyFrame && nowUs() < it.deadlineUs + delayUs() }
        val suffix = if (key >= 0) candidates.subList(key, candidates.size) else emptyList()
        val until = deadline ?: suffix.firstOrNull()?.let { it.info.receivedTimeUs + Budget.RECOVERY_US }
        if (suffix.isNotEmpty() && until != null && nowUs() < until && suffix.size <= limit() &&
            suffix.all { nowUs() < it.deadlineUs + delayUs() } &&
            suffix.sumOf { it.bytes.size.toLong() } <= Budget.QUEUE_BYTES) {
            frames.clear(); bytes = 0; epoch++; decoded = false; waiting = false; deadline = until; recoveries++
            suffix.forEachIndexed { index, frame ->
                val retained = frame.copy(info = frame.info.copy(streamEpoch = epoch, sequence = ++sequence, discontinuity = index == 0))
                frames.addLast(retained); bytes += retained.bytes.size
            }
            acceptRecovery()
            diagnostic("video queue retained IDR reason=$reason epoch=$epoch queued=${frames.size} bytes=$bytes deadlineUs=$until")
        } else {
            discontinuity(reason, false)
            // A failed window ends; only a new complete IDR can start another one.
            if (deadline?.let { nowUs() >= it } == true) deadline = null
        }
    }

    private fun checkAge() {
        val first = frames.peekFirst()
        if (waiting) {
            if (first != null && nowUs() >= first.deadlineUs + delayUs()) { frames.clear(); bytes = 0 }
            if (deadline?.let { nowUs() >= it } == true) deadline = null
            return
        }
        finishIfCaughtUp()
        if (deadline?.let { nowUs() >= it } == true ||
            first != null && nowUs() >= first.deadlineUs + delayUs()) recoverLocal("READ_AGE")
        observePressure()
    }

    private fun observePressure() {
        val age = frames.peekFirst()?.let { nowUs() - it.info.receivedTimeUs } ?: 0L
        if ((frames.size > Budget.SOFT_FRAMES || age > Budget.SOFT_AGE_US) && nowUs() >= nextReportUs) {
            nextReportUs = nowUs() + 30_000_000
            diagnostic("video queue catchup epoch=$epoch queued=${frames.size} bytes=$bytes oldestAgeUs=$age " +
                "ageLimitUs=${Budget.VIDEO_AGE_US} deadlineUs=$deadline")
        }
    }

    fun peek(): Frame? { checkAge(); return frames.peekFirst() }
    fun remove(): Frame = frames.removeFirst().also { bytes -= it.bytes.size }
    fun reportDecoded(streamEpoch: Long): Boolean {
        if (streamEpoch != epoch || waiting || decoded) return false
        decoded = true; finishIfCaughtUp(); return true
    }
    fun reportSubmitted(streamEpoch: Long) { if (streamEpoch == epoch) finishIfCaughtUp() }
    private fun finishIfCaughtUp() {
        if (deadline != null && decoded && frames.size <= Budget.SOFT_FRAMES &&
            frames.all { nowUs() - it.info.receivedTimeUs <= Budget.SOFT_AGE_US + delayUs() }) {
            diagnostic("video recovery buffer event=end reason=CAUGHT_UP epoch=$epoch deadlineUs=$deadline")
            deadline = null
        }
    }
}
