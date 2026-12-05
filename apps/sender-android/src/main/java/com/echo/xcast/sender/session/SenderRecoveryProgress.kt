package com.echo.xcast.sender.session

import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.adaptive.VideoLatencyBudget

/** Caller holds the sender lock. Remembers progress and bounds a tail against the original deadline. */
internal class SenderRecoveryProgress {
    private var decodedAtUs = Long.MIN_VALUE / 2
    private var feedbackAtUs = Long.MIN_VALUE / 2
    private val receiveQueue = QueueEvidence()
    private val decodeQueue = QueueEvidence()
    private val receiveAgeUs get() = receiveQueue.ageUs
    private val decodeAgeUs get() = decodeQueue.ageUs
    private var decodeEvidence = "missing"
    private var localGraceDeadlineUs: Long? = null

    fun reset() {
        decodedAtUs = Long.MIN_VALUE / 2; feedbackAtUs = Long.MIN_VALUE / 2
        receiveQueue.reset(); decodeQueue.reset()
        decodeEvidence = "missing"
        localGraceDeadlineUs = null
    }

    /** A new local burst is allowed only after the old queue has actually caught up. */
    fun observeLocalQueue(frameCount: Int, completionAgeUs: Long) {
        if (frameCount <= VideoLatencyBudget.SOFT_FRAMES && completionAgeUs in 0..VideoLatencyBudget.SOFT_AGE_US)
            localGraceDeadlineUs = null
    }

    fun observe(value: NetworkFeedback, nowUs: Long, keySentUs: Long, damaged: Boolean) {
        if (nowUs < keySentUs) return
        feedbackAtUs = nowUs
        if (damaged || value.expiredAu > 0) {
            decodedAtUs = Long.MIN_VALUE / 2
            receiveQueue.reset(); decodeQueue.reset()
            receiveQueue.observe(value.receiveQueueUs, nowUs)
            decodeEvidence = "damaged"
            return
        }
        receiveQueue.observe(value.receiveQueueUs, nowUs)
        // APP reports can have no new 500ms playback window. Keep the prior evidence,
        // but neither refresh its age nor pretend a reported decode backlog has drained.
        if (value.playbackWindowMs > 0) {
            decodeQueue.observe(value.decodeQueueUs, nowUs, progressing = value.decoded > 0)
            if (value.decoded > 0) { decodedAtUs = nowUs; decodeEvidence = "decoded" }
        }
    }

    fun caughtUp(nowUs: Long, frameCount: Int, completionAgeUs: Long): Boolean =
        freshProgress(nowUs) &&
            receiveAgeUs <= VideoLatencyBudget.SOFT_AGE_US && decodeAgeUs <= VideoLatencyBudget.SOFT_AGE_US &&
            frameCount <= VideoLatencyBudget.SOFT_FRAMES && completionAgeUs in 0..VideoLatencyBudget.SOFT_AGE_US

    /** Rare admission fallback for local waiting, never a new receiver or pacing budget. */
    fun burstDeadline(enqueuedUs: Long, nowUs: Long, recoveryDeadlineUs: Long?, queuedCompletionUs: Long,
        diagnostic: ((String) -> Unit)? = null): Long? {
        // Ordinary local queue age is independent of the receiver's first-arrival clock.
        // An existing recovery can only finish its tail within 1s of the ORIGINAL end;
        // successive frames/feedback never move that end, and the whole queued tail must fit.
        val until = recoveryDeadlineUs?.plus(1_000_000) ?: (localGraceDeadlineUs ?: (enqueuedUs + LOCAL_QUEUE_LIMIT_US))
        val reportAge = (nowUs - feedbackAtUs).takeIf { feedbackAtUs != Long.MIN_VALUE / 2 }
        val decodedAge = (nowUs - decodedAtUs).takeIf { decodedAtUs != Long.MIN_VALUE / 2 }
        val tailSlack = until - queuedCompletionUs - VideoLatencyBudget.SCENE_COMPLETION_RESERVE_US
        val reason = when {
            reportAge == null -> "feedback_missing"
            reportAge !in 0..500_000 -> "feedback_stale"
            decodedAge == null -> "decode_missing"
            decodedAge !in 0..1_000_000 -> "decode_stale"
            !receiveQueue.canDrain(nowUs) -> "receive_backlog"
            !decodeQueue.canDrain(nowUs) -> "decode_backlog"
            nowUs >= until -> "grace_expired"
            tailSlack < 0 -> "tail_over_budget"
            else -> "eligible"
        }
        // The callback is supplied only after the diagnostic rate gate on a rejected AU.
        diagnostic?.invoke("graceReason=$reason graceRemainingUs=${until - nowUs} " +
            "tailSendUs=${queuedCompletionUs - nowUs} tailSlackUs=$tailSlack " +
            "proofFeedbackAgeUs=$reportAge proofDecodedAgeUs=$decodedAge decodeEvidence=$decodeEvidence " +
            "proofReceiveQueueUs=${receiveAgeUs.takeIf { it != Long.MAX_VALUE }} " +
            "proofDecodeQueueUs=${decodeAgeUs.takeIf { it != Long.MAX_VALUE }} " +
            receiveQueue.diagnostic("receive", nowUs) + " " + decodeQueue.diagnostic("decode", nowUs))
        if (reason != "eligible") return null
        if (recoveryDeadlineUs == null) localGraceDeadlineUs = until
        return until
    }

    companion object {
        const val LOCAL_QUEUE_LIMIT_US = 500_000L

        /** Weak receiver assembly budgets must not authorize seconds of ordinary local waiting. */
        fun capLocalDeadline(enqueuedUs: Long, completionUs: Long, admittedUs: Long?): Long? {
            val deadline = minOf(admittedUs ?: return null, enqueuedUs + LOCAL_QUEUE_LIMIT_US)
            return deadline.takeIf { completionUs <= it - VideoLatencyBudget.SCENE_COMPLETION_RESERVE_US }
        }
    }

    private fun freshProgress(nowUs: Long) =
        nowUs - feedbackAtUs in 0..500_000 && nowUs - decodedAtUs in 0..1_000_000

    /** Constant storage; updated by accepted feedback, never by an RTP packet or a sent frame. */
    private class QueueEvidence {
        var ageUs = Long.MAX_VALUE
            private set
        private var atUs = Long.MIN_VALUE / 2
        private var fallStartedUs = 0L
        private var falls = 0
        private var fallUs = 0L

        fun reset() {
            ageUs = Long.MAX_VALUE; atUs = Long.MIN_VALUE / 2
            fallStartedUs = 0; falls = 0; fallUs = 0
        }

        fun observe(age: Long, nowUs: Long, progressing: Boolean = true) {
            // Repeated/batched timestamps and long feedback gaps cannot prove a trend.
            // Empty playback windows never call this method for the decoder queue.
            if (progressing && nowUs - atUs in 1..1_000_000 && ageUs - age >= 10_000) {
                if (falls == 0) fallStartedUs = atUs
                falls = (falls + 1).coerceAtMost(2)
                fallUs += ageUs - age
            } else {
                falls = 0; fallUs = 0; fallStartedUs = nowUs
            }
            ageUs = age; atUs = nowUs
        }

        fun canDrain(nowUs: Long): Boolean {
            // A small queue with fresh decode progress is ordinary scheduling jitter.
            if (ageUs <= 150_000) return true
            // Larger queues need two real decreases across time; stalled/rising queues
            // and severe backlog never borrow more time from the recovery deadline.
            return ageUs <= 500_000 && nowUs - atUs in 0..1_000_000 &&
                falls >= 2 && atUs - fallStartedUs >= 200_000 && fallUs >= 50_000
        }

        fun diagnostic(prefix: String, nowUs: Long): String {
            val state = when {
                ageUs == Long.MAX_VALUE -> "unknown"
                ageUs <= 150_000 -> "light"
                ageUs > 500_000 -> "hard_backlog"
                canDrain(nowUs) -> "draining"
                else -> "drain_unproven"
            }
            return "${prefix}QueueState=$state ${prefix}FallSamples=$falls ${prefix}FallUs=$fallUs"
        }
    }
}
