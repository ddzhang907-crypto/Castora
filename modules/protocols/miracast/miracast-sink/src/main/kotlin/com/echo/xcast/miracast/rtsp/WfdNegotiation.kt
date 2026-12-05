package com.echo.xcast.miracast.rtsp

import java.net.URI
import com.echo.xcast.miracast.wire.UibcCapabilities
import com.echo.xcast.miracast.hdcp.HdcpNegotiation
import com.echo.xcast.miracast.rtsp.VideoQuality

enum class WfdCapabilityProfile { STANDARD, EXPLICIT_NONE, PREFER_720P }

/** WFD control semantics only. The connection executes effects and owns all I/O. */
class WfdNegotiation(private val host: String, private val rtpPort: Int, private val rtcpPort: Int,
    private val diagnostic: (String) -> Unit = {},
    private val capabilityProfile: WfdCapabilityProfile = WfdCapabilityProfile.STANDARD,
    private val video: WfdVideoCapabilities = WfdVideoCapabilities(VideoQuality.NORMAL),
    private val uibc: UibcCapabilities = UibcCapabilities.NONE, private val hdcpPort: Int? = null) {
    var protectedMedia = false; private set
    var selectedUibc = UibcCapabilities.NONE; private set
    var videoDimensions: Pair<Int, Int>? = null; private set
    var videoMime: String = "video/avc"; private set
    private val advertisedExtensions = mutableSetOf<String>()
    private val recovery = IdrRecovery(diagnostic)
    sealed interface Effect {
        data class Send(val message: RtspMessage) : Effect
        data object ReserveMedia : Effect
        data class Transport(val rtpPort: Int?, val rtcpPort: Int?) : Effect
        data object Playing : Effect
        data object Paused : Effect
        data object Closed : Effect
        data class UibcSelected(val value: UibcCapabilities) : Effect
        data class UibcEnabled(val enabled: Boolean) : Effect
    }
    enum class Phase { NEGOTIATING, SETUP, PLAY, PLAYING, PAUSED, CLOSING, CLOSED }
    var phase = Phase.NEGOTIATING; private set
    private var cseq = 1
    private val requests = linkedMapOf<Int, String>()
    private var optionsSent = false
    private var capabilitiesReported = false
    private var url: String? = null
    private var session: String? = null
    var keepAliveMs = 60_000L; private set
    val hasPending get() = requests.isNotEmpty()

    fun receive(message: RtspMessage): List<Effect> {
        if (phase == Phase.CLOSED) return emptyList()
        return if (message.status != null) response(message) else request(message)
    }
    private fun response(message: RtspMessage): List<Effect> {
        if (recovery.response(message.cseq, requireNotNull(message.status))) return emptyList()
        val method = requests.remove(message.cseq) ?: error("Unexpected RTSP response CSeq=${message.cseq}")
        if (phase == Phase.CLOSING && method != "TEARDOWN") return emptyList()
        check(message.status == 200) { "$method rejected: ${message.status}" }
        return when (method) {
            "SETUP" -> {
                val rawTransport = message.header("transport")
                // Once per SETUP response, including rejected responses. Never dump media/heartbeats.
                diagnostic("SETUP transport=${rawTransport?.take(1024) ?: "<missing>"}")
                val transport = WfdTransport.parse(requireNotNull(rawTransport) { "Missing SETUP Transport" })
                val value = requireNotNull(message.header("session")) { "Missing RTSP Session" }
                session = value.substringBefore(';').trim().also { require(it.isNotEmpty() && it.length <= 256) }
                Regex("timeout=(\\d+)").find(value)?.groupValues?.get(1)?.toLongOrNull()?.let {
                    keepAliveMs = it.coerceIn(10, 120) * 1000
                }
                phase = Phase.PLAY
                listOf(Effect.Transport(transport.rtpPort, transport.rtcpPort), Effect.ReserveMedia)
            }
            "PLAY" -> { phase = Phase.PLAYING; listOf(Effect.Playing) }
            "PAUSE" -> { phase = Phase.PAUSED; listOf(Effect.Paused) }
            "TEARDOWN" -> { phase = Phase.CLOSED; listOf(Effect.Closed) }
            else -> emptyList()
        }
    }
    fun mediaReserved(): List<Effect> {
        check(phase == Phase.PLAY)
        return listOf(send("PLAY", requireNotNull(url)))
    }
    private fun request(message: RtspMessage): List<Effect> {
        message.header("session")?.let { require(session == null || it.substringBefore(';').trim() == session) }
        return when (message.method) {
            "OPTIONS" -> buildList {
                add(Effect.Send(RtspMessage.response(message, headers = mapOf("public" to "org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER"))))
                if (!optionsSent) { optionsSent = true; add(send("OPTIONS", "*", mapOf("require" to "org.wfa.wfd1.0"))) }
            }
            "GET_PARAMETER" -> {
                val requested = message.body.lineSequence().map { it.substringBefore(':').trim() }
                    .filter { it.isNotEmpty() }.distinct().toList()
                val available = capabilities.toMutableMap().apply {
                    if ("wfd2_video_formats" in requested && containsKey("wfd2_video_formats")) remove("wfd_video_formats")
                }
                // Match MixCast: omit unknown extensions. "none" is a defined value for some
                // WFD parameters, not a valid generic value for vendor versions/IDs/bitmaps.
                val body = requested.mapNotNull { name -> available[name]?.let { "$name: $it\r\n" } }.joinToString("")
                advertisedExtensions += requested.filter { it in available && it in setOf("wfd2_video_formats", "wfdx_video_formats") }
                if (requested.isNotEmpty() && !capabilitiesReported && phase == Phase.NEGOTIATING) {
                    capabilitiesReported = true
                    diagnostic("WFD capabilities omitted=${requested.filterNot(available::containsKey).joinToString(",").take(1024)}")
                }
                listOf(Effect.Send(RtspMessage.response(message, body = body,
                    headers = mapOf("content-type" to "text/parameters", "content-length" to "0"))))
            }
            "SET_PARAMETER" -> {
                val params = message.body.lineSequence().filter { it.isNotBlank() }.associate { line ->
                    require(':' in line); line.substringBefore(':').trim() to line.substringAfter(':').trim()
                }
                val trigger = params["wfd_trigger_method"]
                if (trigger in listOf("PAUSE", "PLAY") &&
                    (phase !in listOf(Phase.PLAYING, Phase.PAUSED) || hasPlaybackPending))
                    return listOf(Effect.Send(RtspMessage.response(message, 455)))
                params["wfd_content_protection"]?.let {
                    require(phase == Phase.NEGOTIATING) { "Content protection cannot change in an active session" }
                    require(it == "none" || hdcpPort != null && HdcpNegotiation.port(it) == hdcpPort) { "HDCP is unavailable" }
                    protectedMedia = it != "none"
                }
                val selected = params["wfd_uibc_capability"]?.let { value ->
                    val candidate = runCatching { UibcCapabilities.parse(value) }.getOrNull()
                        ?: return listOf(Effect.Send(RtspMessage.response(message, 400)))
                    if (candidate.available && (!uibc.available || candidate.port == null ||
                        candidate.intersect(uibc) != candidate)) return listOf(Effect.Send(RtspMessage.response(message, 400)))
                    candidate
                }
                val setting = params["wfd_uibc_setting"]
                if (setting != null && setting !in listOf("enable", "disable")) return listOf(Effect.Send(RtspMessage.response(message, 400)))
                params["wfd_presentation_URL"]?.let {
                    check(phase == Phase.NEGOTIATING)
                    val value = it.substringBefore(' ')
                    val parsed = URI(value)
                    // WFD senders commonly use a placeholder authority. This URI is echoed as
                    // the request target on the existing TCP connection, never opened or resolved.
                    val authorities = setOf(host, "255.255.255.255", "0.0.0.0", "localhost", "127.0.0.1")
                    require(parsed.scheme == "rtsp" && parsed.host in authorities && parsed.userInfo == null && parsed.fragment == null) { "Unsupported WFD presentation URI" }
                    url = value
                }
                params["wfd_audio_codecs"]?.let { require(it == "none" || it.matches(Regex("(?:AAC 00000001|LPCM 0000000[123]) [0-9a-fA-F]{2}"))) { "Unsupported WFD audio: $it" } }
                val extendedKey = when {
                    "wfd2_video_formats" in params -> "wfd2_video_formats"
                    "wfdx_video_formats" in params -> "wfdx_video_formats"
                    else -> null
                }
                if (extendedKey != null) {
                    require(phase == Phase.NEGOTIATING)
                    require(extendedKey in advertisedExtensions) { "Unadvertised WFD video extension" }
                    val selectedVideo = video.extended.select(params.getValue(extendedKey), extendedKey == "wfd2_video_formats")
                    require(!protectedMedia || !selectedVideo.hevc && selectedVideo.width <= 1920) { "Protected extended video unavailable" }
                    videoDimensions = selectedVideo.width to selectedVideo.height
                    videoMime = selectedVideo.mime
                } else params["wfd_video_formats"]?.let(::validateVideo)
                require(!protectedMedia || videoMime == "video/avc" && (videoDimensions?.first ?: 1920) <= 1920) {
                    "Protected extended video unavailable"
                }
                buildList {
                    add(Effect.Send(RtspMessage.response(message)))
                    selected?.let { selectedUibc = it; add(Effect.UibcSelected(it)) }
                    setting?.let { add(Effect.UibcEnabled(it == "enable" && selectedUibc.available)) }
                    when (params["wfd_trigger_method"]) {
                        "SETUP" -> {
                            check(phase == Phase.NEGOTIATING && url != null)
                            phase = Phase.SETUP
                            add(send("SETUP", requireNotNull(url), mapOf("transport" to "RTP/AVP/UDP;unicast;client_port=$rtpPort-$rtcpPort")))
                        }
                        "TEARDOWN" -> addAll(teardown())
                        "PAUSE" -> addAll(setPaused(true))
                        "PLAY" -> addAll(setPaused(false))
                        null -> Unit
                        else -> error("Unsupported WFD trigger")
                    }
                }
            }
            "TEARDOWN" -> { phase = Phase.CLOSED; listOf(Effect.Send(RtspMessage.response(message)), Effect.Closed) }
            else -> listOf(Effect.Send(RtspMessage.response(message, 405)))
        }
    }
    fun recoverVideo(needed: Boolean, nowMs: Long): List<Effect> = buildList {
        recovery.tick(needed, phase == Phase.PLAYING, nowMs) {
            val request = send("SET_PARAMETER", requireNotNull(url), mapOf("content-type" to "text/parameters"), "wfd_idr_request\r\n")
            requests.remove(request.message.cseq)
            add(request)
            request.message.cseq
        }
    }
    val hasPlaybackPending get() = requests.values.any { it == "PAUSE" || it == "PLAY" }
    fun setPaused(paused: Boolean): List<Effect> {
        check(phase in listOf(Phase.PLAYING, Phase.PAUSED)) { "No established playback" }
        check(!hasPlaybackPending) { "Playback command is pending" }
        if ((phase == Phase.PAUSED) == paused) return emptyList()
        return listOf(send(if (paused) "PAUSE" else "PLAY", requireNotNull(url)))
    }
    fun teardown(): List<Effect> {
        if (phase in listOf(Phase.CLOSING, Phase.CLOSED)) return emptyList()
        if (session == null) { phase = Phase.CLOSED; return listOf(Effect.Closed) }
        phase = Phase.CLOSING
        return listOf(send("TEARDOWN", requireNotNull(url)))
    }
    private fun send(method: String, uri: String, headers: Map<String, String> = emptyMap(), body: String = ""): Effect.Send {
        check(requests.size < 8)
        val sequence = cseq++; requests[sequence] = method
        return Effect.Send(RtspMessage("$method $uri RTSP/1.0", mapOf("cseq" to sequence.toString()) + headers +
            (session?.let { mapOf("session" to it) } ?: emptyMap()), body))
    }
    private val capabilities get() = mapOf(
        // Keep the supported modes identical; only the native preference changes in the experiment.
        "wfd_video_formats" to "${video.native(capabilityProfile == WfdCapabilityProfile.PREFER_720P)} " +
            "00 03 10 ${video.ceaMask.toString(16).padStart(8, '0')} 00000000 00000000 00 0000 0000 00 none none",
        "wfd_audio_codecs" to "AAC 00000001 00, LPCM 00000003 00",
        // M3's second WFD port is not the RTCP port. Stagefright rejects nonzero values;
        // MixCast also uses zero here. The actual RTP/RTCP pair is advertised in SETUP.
        "wfd_client_rtp_ports" to "RTP/AVP/UDP;unicast $rtpPort 0 mode=play",
        "wfd_content_protection" to (hdcpPort?.let(HdcpNegotiation::capability) ?: "none"), "wfd_uibc_capability" to uibc.encode(),
        "wfd_display_edid" to "none", "wfd_coupled_sink" to "none", "wfd_connector_type" to "05",
        "wfd_standby_resume_capability" to "none",
        "wfd_idr_request_capability" to "1",
    ) + buildMap {
        // Protected playback has its own decoder contract and does not inherit clear-stream HEVC/UHD.
        if (hdcpPort == null) {
            video.extended.encode(true)?.let {
                put("wfd2_video_formats", it)
                // Some sources require this EDID as well as R2 UHD bits to select 4K.
                if (video.extended.modes.any { mode -> mode.width == 3840 && mode.height == 2160 })
                    put("wfd_display_edid", UHD_DISPLAY_EDID)
            }
            video.extended.encode(false)?.let { put("wfdx_video_formats", it) }
        }
    } + if (capabilityProfile == WfdCapabilityProfile.EXPLICIT_NONE) mapOf(
        // Only extensions whose specifications explicitly define "none" as unsupported.
        "microsoft_latency_management_capability" to "none",
        "microsoft_color_space_conversion" to "none",
        "microsoft_cursor" to "none",
    ) else emptyMap()
    private fun validateVideo(value: String) {
        val fields = value.split(Regex("\\s+"))
        require(fields.size >= 13 && fields[4].toLong(16) != 0L && fields[4].toLong(16) and video.ceaMask.inv() == 0L &&
            fields[5].toLong(16) == 0L && fields[6].toLong(16) == 0L) { "Video mode outside advertised quality/hardware capabilities" }
        videoDimensions = requireNotNull(video.dimensions(fields[4].toLong(16))) { "Select exactly one CEA mode" }
        videoMime = "video/avc"
    }
}
