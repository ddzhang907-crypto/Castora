package com.echo.xcast.realtime.diagnostics

import com.echo.xcast.api.SampleInfo
import com.echo.xcast.api.SampleStreamLease

/** Internal to the TS backend; native AirPlay leases do not implement this diagnostic hook. */
internal interface VideoDiagnosticLease : SampleStreamLease {
    val videoDiagnostics: VideoStartupDiagnostics?
}

internal class VideoStartupDiagnostics(
    private val track: Long,
    private val nowUs: () -> Long,
    private val diagnostic: (String) -> Unit,
) {
    private var codecState = "NOT_CREATED"
    private var firstOutput = false
    private var decoded = false
    private var lastSubmittedIdr: Long? = null
    private val idrs = linkedSetOf<Long>()
    private val clearedIdrs = linkedSetOf<Long>()
    private val causes = linkedMapOf<String, Long>()
    private var nextQueueReport = 0L

    @Synchronized fun codec(state: String) {
        // Queue/IDR evidence includes this state; individual transitions are redundant.
        codecState = state
    }

    @Synchronized fun idr(stage: String, info: SampleInfo, generation: Long? = null) {
        if (firstOutput || !info.keyFrame || stage == "dequeued") return
        if (stage == "queued" && idrs.size < 8) idrs += info.sequence
        if (stage == "submitted") lastSubmittedIdr = info.sequence
        // First output and queue failures carry the useful IDR evidence; no per-stage logging.
    }

    @Synchronized fun queue(reason: String, reset: Boolean, queuedIdr: Long? = null, action: String? = null, detail: () -> String) {
        val count = (causes[reason] ?: 0) + 1
        causes[reason] = count
        // Routine initialization and the second close notification do not indicate loss.
        if (reason == "READER_CLOSE" || reason == "FORMAT_CHANGE" && count == 1L && queuedIdr == null ||
            reason == "WAITING_FOR_IDR" && !firstOutput && queuedIdr == null) return
        val now = nowUs()
        // Do not hide the loss of a tracked startup IDR behind an earlier empty-queue
        // notification with the same reason. At most eight such resets per track.
        val clearsTrackedIdr = !firstOutput && reset && queuedIdr != null &&
            queuedIdr in idrs && clearedIdrs.add(queuedIdr)
        if (!clearsTrackedIdr && count > 1 && now < nextQueueReport) return
        nextQueueReport = now + 30_000_000
        diagnostic("video queue reason=$reason action=${action ?: if (reset) "reset" else "coalesced"} track=$track " +
            "atUs=$now codec=$codecState firstOutput=$firstOutput ${detail()} counts=$causes")
    }

    @Synchronized fun decoded(ptsUs: Long) {
        if (decoded || firstOutput) return
        decoded = true
        diagnostic("video startup event=first_decoded track=$track atUs=${nowUs()} ptsUs=$ptsUs lastSubmittedIdr=$lastSubmittedIdr")
    }

    @Synchronized fun output(observation: String, atMs: Long) {
        if (firstOutput) return
        firstOutput = true
        // This identifies the latest submitted IDR, not necessarily the picture displayed.
        diagnostic("video startup event=first_output track=$track atMs=$atMs observation=$observation lastSubmittedIdr=$lastSubmittedIdr")
    }
}
