package com.echo.xcast.sender.transport

import android.system.Os

/** Owned by the dedicated send worker. Never changes process-wide policy or the RTP pacing budget. */
internal class SenderTimerSlack(
    private val readNs: () -> Long = { Os.prctl(GET_TIMER_SLACK, 0, 0, 0, 0).toLong() },
    private val writeNs: (Long) -> Unit = { Os.prctl(SET_TIMER_SLACK, it, 0, 0, 0) },
    private val changed: (String) -> Unit = {},
) : AutoCloseable {
    private var nextCheckUs = 0L
    private var originalNs: Long? = null
    private var disabled = false
    private var adjusted = false

    fun refresh(nowUs: Long) {
        if (disabled || nowUs < nextCheckUs) return
        nextCheckUs = nowUs + 200_000
        try {
            val before = readNs()
            check(before > 0) { "Invalid timer slack: $before" }
            if (originalNs == null) originalNs = before
            // Android/OEM task profiles can increase slack again when the app leaves the foreground.
            if (before > MAX_SLACK_NS) {
                writeNs(MAX_SLACK_NS)
                adjusted = true
                changed("event=sender_timer_slack previousNs=$before appliedNs=${readNs()}")
            }
        } catch (failure: Exception) {
            disabled = true
            changed("event=sender_timer_slack unavailable=${failure.javaClass.simpleName}")
        }
    }

    override fun close() {
        val original = originalNs ?: return
        if (adjusted) runCatching {
            // Do not overwrite a newer task profile at worker shutdown.
            if (readNs() == MAX_SLACK_NS) writeNs(original)
        }
    }

    companion object {
        // Stable Linux prctl UAPI constants, absent from Android's public OsConstants.
        const val SET_TIMER_SLACK = 29
        const val GET_TIMER_SLACK = 30
        const val MAX_SLACK_NS = 50_000L
    }
}
