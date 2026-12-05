package com.echo.xcast.miracast.rtsp

/** Driven exclusively by the RTSP worker. Optional feedback never enters mandatory timeouts. */
class IdrRecovery(private val diagnostic: (String) -> Unit = {}) {
    private var needed = false
    private var disabled = false
    private var attempts = 0
    private var lastSent: Long? = null
    private var pending: Int? = null
    private var requestsSent = 0L
    private var responses = 0L
    private var timeouts = 0L
    private var requestLogAt = 0L
    private var timeoutLogAt = 0L
    // Consecutive IDR CSeqs collapse to a range, so even very late replies remain harmless.
    private val issued = mutableListOf<IntRange>()
    fun tick(recoveryNeeded: Boolean, playing: Boolean, nowMs: Long, send: () -> Int) {
        if (!recoveryNeeded && needed) attempts = 0
        needed = recoveryNeeded
        if (pending != null && nowMs - requireNotNull(lastSent) >= 1000) {
            timeouts++
            if (timeouts == 1L || nowMs >= timeoutLogAt) {
                diagnostic("IDR response timeout cseq=$pending total=$timeouts")
                timeoutLogAt = nowMs + 30_000
            }
            pending = null
        }
        val interval = if (attempts >= 3) 3000 else 1000
        if (!needed || !playing || disabled || pending != null || lastSent?.let { nowMs - it < interval } == true) return
        val sequence = send()
        if (issued.lastOrNull()?.last == sequence - 1) issued[issued.lastIndex] = issued.last().first..sequence
        else issued += sequence..sequence
        pending = sequence; lastSent = nowMs; attempts++
        requestsSent++
        // Keep first request, transition to backoff, and a bounded cumulative report.
        if (requestsSent == 1L || attempts == 3 || nowMs >= requestLogAt) {
            diagnostic("IDR request cseq=$sequence attempt=$attempts total=$requestsSent responses=$responses timeouts=$timeouts")
            requestLogAt = nowMs + 30_000
        }
    }
    fun response(cseq: Int, status: Int): Boolean {
        if (issued.none { cseq in it }) return false
        responses++
        if (responses == 1L || status != 200) diagnostic("IDR response cseq=$cseq status=$status pending=${pending == cseq}")
        if (pending == cseq) pending = null
        if (status in listOf(400, 405, 451, 501)) { disabled = true; diagnostic("IDR unsupported; waiting for natural IDR") }
        return true
    }
}
