package com.echo.xcast.miracast.source

import com.echo.xcast.miracast.wire.UibcCapabilities
import com.echo.xcast.miracast.hdcp.HdcpNegotiation

/** Serial actor logic. Effects execute outside the actor; no platform/media dependencies. */
class WfdSourceSession(
    private val localHost: String,
    val sessionId: String,
    val config: SourceConfig,
    private val serverPorts: Pair<Int, Int>,
    private val uibc: UibcCapabilities = UibcCapabilities.NONE,
) {
    enum class Phase { OPTIONS, CAPABILITIES, PREPARING, CONFIGURING, SETUP, READY, PLAYING, PAUSED, CLOSING, CLOSED }
    sealed interface Effect {
        data class Send(val message: RtspMessage) : Effect
        data object Prepare : Effect
        data class UibcSelected(val value: UibcCapabilities) : Effect
        data class UibcEnabled(val enabled: Boolean) : Effect
        data class Transport(val rtp: Int, val rtcp: Int?) : Effect
        data object Play : Effect
        data object Pause : Effect
        data object RequestIdr : Effect
        data class Close(val reason: String) : Effect
    }
    var phase = Phase.OPTIONS; private set
    var hdcpPort: Int? = null; private set
    private var selectedUibc = UibcCapabilities.NONE
    private data class Pending(val purpose: String, val sentMs: Long)
    private val pending = linkedMapOf<Int, Pending>()
    private var sequence = 1
    private var sinkOptions = false
    private var sourceOptions = false
    private var aliveAt = 0L
    private var phaseAt = 0L
    private var heartbeatAt = 0L
    private var advertisedRtp = 0
    private var playbackRequest: Pair<Boolean, Long>? = null
    private val uri = "rtsp://$localHost/wfd1.0/streamid=0"

    fun start(nowMs: Long): List<Effect> {
        aliveAt = nowMs; phaseAt = nowMs
        return listOf(send("OPTIONS", "*", "OPTIONS", nowMs, mapOf("Require" to "org.wfa.wfd1.0")))
    }
    private fun send(method: String, target: String = uri, purpose: String = method, nowMs: Long,
                     headers: Map<String, String> = emptyMap(), body: String = ""): Effect.Send {
        check(pending.size < 8)
        val seq = sequence++; pending[seq] = Pending(purpose, nowMs)
        return Effect.Send(RtspMessage("$method $target RTSP/1.0", mapOf("CSeq" to seq.toString()) +
            (if (phase in listOf(Phase.READY, Phase.PLAYING, Phase.PAUSED, Phase.CLOSING)) mapOf("Session" to sessionId) else emptyMap()) + headers, body))
    }
    fun receive(message: RtspMessage, nowMs: Long): List<Effect> {
        if (phase == Phase.CLOSED) return emptyList()
        if (message.status != null) {
            val request = pending.remove(message.cseq) ?: return emptyList() // Late or duplicate response.
            if (request.purpose == "TEARDOWN") return close("local_stop")
            check(message.status == 200) { "${request.purpose} rejected: ${message.status}" }
            aliveAt = nowMs
            return when (request.purpose) {
                "OPTIONS" -> { sourceOptions = true; queryWhenReady(nowMs) }
                "M3" -> {
                    val params = WfdParameters.parse(message.body)
                    WfdParameters.validateCapabilities(params, config)
                    advertisedRtp = params.getValue("wfd_client_rtp_ports").split(Regex("\\s+"))[1].toInt()
                    phase = Phase.PREPARING; phaseAt = nowMs
                    if (config.hdcp) hdcpPort = HdcpNegotiation.port(params["wfd_content_protection"] ?: "none")
                    selectedUibc = if (config.uibc) uibc.intersect(runCatching {
                        UibcCapabilities.parse(params["wfd_uibc_capability"] ?: "none")
                    }.getOrDefault(UibcCapabilities.NONE)) else UibcCapabilities.NONE
                    (if (selectedUibc.available) listOf(Effect.UibcSelected(selectedUibc)) else emptyList()) + Effect.Prepare
                }
                "M4" -> {
                    phase = Phase.SETUP; phaseAt = nowMs
                    listOf(send("SET_PARAMETER", purpose = "M5", nowMs = nowMs, headers = parameters,
                        body = "wfd_trigger_method: SETUP\r\n"))
                }
                else -> emptyList()
            }
        }
        val suppliedSession = message.header("Session")?.substringBefore(';')?.trim()
        if (suppliedSession != null && suppliedSession != sessionId) return listOf(reply(message, 454))
        aliveAt = nowMs
        return when (message.method) {
            "OPTIONS" -> {
                sinkOptions = true
                listOf(reply(message, headers = mapOf("Public" to "org.wfa.wfd1.0, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER"))) + queryWhenReady(nowMs)
            }
            "SETUP" -> {
                if (phase != Phase.SETUP) return listOf(reply(message, 455))
                val ports = runCatching { WfdParameters.clientPorts(requireNotNull(message.header("Transport"))) }.getOrNull()
                    ?: return listOf(reply(message, 461))
                if (ports.first != advertisedRtp) return listOf(reply(message, 461))
                phase = Phase.READY; phaseAt = nowMs; heartbeatAt = nowMs
                listOf(reply(message, headers = mapOf("Session" to "$sessionId;timeout=60", "Transport" to
                    "RTP/AVP/UDP;unicast;client_port=${ports.first}${ports.second?.let { "-$it" }.orEmpty()};server_port=${serverPorts.first}-${serverPorts.second}")),
                    Effect.Transport(ports.first, ports.second))
            }
            "PLAY" -> {
                if (phase !in listOf(Phase.READY, Phase.PAUSED, Phase.PLAYING)) return listOf(reply(message, 455))
                val changed = phase != Phase.PLAYING
                phase = Phase.PLAYING
                if (playbackRequest?.first == false) playbackRequest = null
                listOf(reply(message, headers = mapOf("Session" to sessionId))) + if (changed) listOf(Effect.Play) else emptyList()
            }
            "PAUSE" -> {
                if (phase !in listOf(Phase.PLAYING, Phase.PAUSED)) return listOf(reply(message, 455))
                val changed = phase != Phase.PAUSED
                phase = Phase.PAUSED
                if (playbackRequest?.first == true) playbackRequest = null
                listOf(reply(message, headers = mapOf("Session" to sessionId))) + if (changed) listOf(Effect.Pause) else emptyList()
            }
            "GET_PARAMETER" -> listOf(reply(message))
            "SET_PARAMETER" -> {
                val p = WfdParameters.parse(message.body)
                when {
                    "wfd_idr_request" in p && phase == Phase.PLAYING -> listOf(reply(message), Effect.RequestIdr)
                    "wfd_uibc_setting" in p -> {
                        val value = p["wfd_uibc_setting"]
                        if (!selectedUibc.available || value !in listOf("enable", "disable")) listOf(reply(message, 400))
                        else listOf(reply(message), Effect.UibcEnabled(value == "enable"))
                    }
                    p["wfd_trigger_method"] == "TEARDOWN" -> listOf(reply(message)) + stop(nowMs)
                    else -> listOf(reply(message, 400))
                }
            }
            "TEARDOWN" -> listOf(reply(message)) + close("remote_teardown")
            else -> listOf(reply(message, 405))
        }
    }
    private fun queryWhenReady(nowMs: Long): List<Effect> {
        if (!sourceOptions || !sinkOptions || phase != Phase.OPTIONS) return emptyList()
        phase = Phase.CAPABILITIES; phaseAt = nowMs
        return listOf(send("GET_PARAMETER", purpose = "M3", nowMs = nowMs, headers = parameters,
            body = "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_content_protection\r\n" +
                if (config.uibc) "wfd_uibc_capability\r\n" else ""))
    }
    fun prepared(nowMs: Long): List<Effect> {
        if (phase != Phase.PREPARING) return emptyList()
        phase = Phase.CONFIGURING; phaseAt = nowMs
        return listOf(send("SET_PARAMETER", purpose = "M4", nowMs = nowMs, headers = parameters, body =
            "wfd_video_formats: ${WfdParameters.video(config.video, config.avcProfile, config.avcLevel)}\r\n" +
            "wfd_audio_codecs: ${WfdParameters.audio(config.audio)}\r\n" +
            "wfd_presentation_URL: $uri none\r\n" +
            "wfd_client_rtp_ports: RTP/AVP/UDP;unicast $advertisedRtp 0 mode=play\r\n" +
            "wfd_content_protection: ${hdcpPort?.let(HdcpNegotiation::capability) ?: "none"}\r\n" +
            if (selectedUibc.available) "wfd_uibc_capability: ${selectedUibc.encode()}\r\nwfd_uibc_setting: enable\r\n" else ""))
    }
    fun tick(nowMs: Long): List<Effect> {
        if (phase == Phase.CLOSED) return emptyList()
        if (phase == Phase.CLOSING) return if (nowMs - phaseAt >= 1000) close("teardown_timeout") else emptyList()
        if (playbackRequest?.let { nowMs - it.second >= 5000 } == true) return close("playback_trigger_timeout")
        val expired = pending.values.firstOrNull { nowMs - it.sentMs >= 5000 }
        if (expired != null) return close("request_timeout:${expired.purpose}")
        if (phase !in listOf(Phase.PLAYING, Phase.PAUSED) && nowMs - phaseAt >= 15000) return close("phase_timeout:$phase")
        if (nowMs - aliveAt >= 60000) return close("session_timeout")
        if (phase in listOf(Phase.READY, Phase.PLAYING, Phase.PAUSED) && nowMs - heartbeatAt >= 20000) {
            heartbeatAt = nowMs
            return listOf(send("GET_PARAMETER", purpose = "KEEPALIVE", nowMs = nowMs))
        }
        return emptyList()
    }
    fun setPaused(paused: Boolean, nowMs: Long): List<Effect> {
        check(phase in listOf(Phase.PLAYING, Phase.PAUSED)) { "Playback control requires an established session" }
        if ((phase == Phase.PAUSED) == paused) return emptyList()
        playbackRequest?.let { check(it.first == paused) { "Playback control is pending" }; return emptyList() }
        playbackRequest = paused to nowMs
        val method = if (paused) "PAUSE" else "PLAY"
        return listOf(send("SET_PARAMETER", purpose = "TRIGGER_$method", nowMs = nowMs,
            headers = parameters, body = "wfd_trigger_method: $method\r\n"))
    }
    fun stop(nowMs: Long): List<Effect> {
        if (phase in listOf(Phase.CLOSED, Phase.CLOSING)) return emptyList()
        if (phase !in listOf(Phase.READY, Phase.PLAYING, Phase.PAUSED)) return close("local_stop")
        pending.clear(); phase = Phase.CLOSING; phaseAt = nowMs
        return listOf(send("TEARDOWN", nowMs = nowMs))
    }
    private fun close(reason: String): List<Effect> {
        phase = Phase.CLOSED; pending.clear(); playbackRequest = null
        return listOf(Effect.Close(reason))
    }
    private fun reply(request: RtspMessage, code: Int = 200, headers: Map<String, String> = emptyMap()) =
        Effect.Send(RtspMessage.response(request, code, headers = headers))
    private val parameters get() = mapOf("Content-Type" to "text/parameters")
}
