package com.echo.xcast.miracast.rtsp

/** Optional bounded startup timing; complete wire logging belongs to RtspWireTrace. */
class RtspHandshakeTrace(
    private val startedAtMs: Long,
    private val connectionAtMs: Long,
    private val diagnostic: (String) -> Unit,
) {
    private data class Request(val method: String, val atMs: Long, val hasBody: Boolean)
    private val incoming = mutableMapOf<Int, Request>()
    private val outgoing = mutableMapOf<Int, Request>()
    private var lastRx: Long? = null
    private var lastTx: Long? = null
    private var capabilitiesAt: Long? = null
    private var event = 0
    private var suppressed = false

    fun active(phase: WfdNegotiation.Phase) = phase == WfdNegotiation.Phase.NEGOTIATING ||
        phase == WfdNegotiation.Phase.SETUP || phase == WfdNegotiation.Phase.PLAY

    fun received(message: RtspMessage, atMs: Long, phase: WfdNegotiation.Phase) {
        if (!begin(phase)) return
        val match = if (message.status != null) outgoing.remove(message.cseq) else null
        if (message.status == null) incoming[message.cseq] = Request(message.method, atMs, message.body.isNotEmpty())
        val timing = buildString {
            if (match != null) append(" match=${match.method} peerResponseMs=${atMs - match.atMs}")
            if (message.method == "SET_PARAMETER") capabilitiesAt?.let { append(" sinceCapabilitiesMs=${atMs - it}") }
        }
        record(message, atMs, phase, "rx", timing)
        lastRx = atMs
    }

    /** atMs is captured after write + flush; writeMs excludes diagnostic formatting/output. */
    fun sent(message: RtspMessage, writeStartedAtMs: Long, atMs: Long, phase: WfdNegotiation.Phase) {
        if (!begin(phase)) return
        val match = if (message.status != null) incoming.remove(message.cseq) else null
        if (message.status == null) outgoing[message.cseq] = Request(message.method, atMs, message.body.isNotEmpty())
        val timing = buildString {
            append(" writeMs=${atMs - writeStartedAtMs}")
            if (match != null) append(" match=${match.method} localResponseMs=${atMs - match.atMs}")
        }
        record(message, atMs, phase, "tx", timing)
        if (match?.method == "GET_PARAMETER" && match.hasBody && message.status == 200) capabilitiesAt = atMs
        lastTx = atMs
    }

    private fun begin(phase: WfdNegotiation.Phase): Boolean {
        if (!active(phase)) return false
        if (event >= MAX_EVENTS) {
            if (!suppressed) {
                suppressed = true
                diagnostic("RTSP handshake connection=$connectionAtMs suppressed=true limit=$MAX_EVENTS")
            }
            return false
        }
        event++
        return true
    }

    private fun record(message: RtspMessage, atMs: Long, phase: WfdNegotiation.Phase,
        direction: String, timing: String) {
        val identity = "connection=$connectionAtMs event=$event dir=$direction"
        diagnostic("RTSP handshake $identity tMs=${atMs - startedAtMs} phase=$phase " +
            "kind=${message.status ?: message.method} cseq=${message.cseq} " +
            "sinceRxMs=${lastRx?.let { atMs - it }} sinceTxMs=${lastTx?.let { atMs - it }}$timing")
    }

    companion object {
        private const val MAX_EVENTS = 48
    }
}
