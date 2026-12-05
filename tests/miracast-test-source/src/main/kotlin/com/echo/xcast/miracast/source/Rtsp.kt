package com.echo.xcast.miracast.source

import java.util.Locale
typealias RtspMessage = com.echo.xcast.miracast.wire.RtspMessage
typealias RtspFramer = com.echo.xcast.miracast.wire.RtspFramer

object WfdParameters {
    fun parse(body: String): Map<String, String> = linkedMapOf<String, String>().apply {
        body.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            val name = line.substringBefore(':').trim()
            require(name.length in 1..128 && !containsKey(name))
            put(name, line.substringAfter(':', "").trim())
        }
    }
    fun validateCapabilities(params: Map<String, String>, config: SourceConfig) {
        val formats = requireNotNull(params["wfd_video_formats"]) { "Missing wfd_video_formats" }.split(Regex("\\s+"), limit = 3)
        require(formats.size == 3)
        val requiredLevel = config.avcLevel
        val levels = listOf(31, 32, 40, 41, 42)
        val supports = formats[2].split(',').any { descriptor ->
            val fields = descriptor.trim().split(Regex("\\s+"))
            if (fields.size < 11) false else {
                val profile = fields[0].toIntOrNull(16) ?: 0
                val level = fields[1].toIntOrNull(16) ?: 0
                val cea = fields[2].toLongOrNull(16) ?: 0
                profile and (if (config.avcProfile == 100) 2 else 1) != 0 && cea and config.video.mask != 0L &&
                    levels.withIndex().any { (index, value) -> level and (1 shl index) != 0 && value >= requiredLevel }
            }
        }
        require(supports) { "Sink does not support ${config.video} with AVC profile ${config.avcProfile} level $requiredLevel" }
        if (config.audio != AudioMode.NONE) {
            val codec = config.audio.name
            val needed = if (config.audio == AudioMode.AAC) 1L else 2L // LC 48k stereo / LPCM 48k PCM16 stereo
            require(params["wfd_audio_codecs"].orEmpty().split(',').any {
                val f = it.trim().split(Regex("\\s+"))
                f.size >= 3 && f[0] == codec && (f[1].toLongOrNull(16) ?: 0) and needed != 0L
            }) { "Sink does not support $codec at 48kHz stereo" }
        }
        val ports = requireNotNull(params["wfd_client_rtp_ports"]).split(Regex("\\s+"))
        require(ports.size >= 3 && ports[0].equals("RTP/AVP/UDP;unicast", true)) { "Only UDP unicast is supported" }
        require((ports[1].toIntOrNull() ?: 0) in 1..65535 && ports[2] == "0") { "Invalid WFD RTP ports" }
        // Content protection is an optional sink capability. This source selects clear media.
    }
    fun video(mode: VideoMode, profile: Int = 66, avcLevel: Int = mode.level): String {
        val level = 1 shl listOf(31, 32, 40, 41, 42).indexOf(avcLevel)
        return "%02x 00 %02x %02x %08x 00000000 00000000 00 0000 0000 00 none none".format(Locale.ROOT, mode.cea shl 3, if (profile == 100) 2 else 1, level, mode.mask)
    }
    fun audio(mode: AudioMode) = when (mode) {
        AudioMode.AAC -> "AAC 00000001 00"; AudioMode.LPCM -> "LPCM 00000002 00"; AudioMode.NONE -> "none"
    }
    fun clientPorts(transport: String): Pair<Int, Int?> {
        val fields = transport.split(';').map { it.trim() }
        require(fields[0].uppercase(Locale.ROOT) in listOf("RTP/AVP", "RTP/AVP/UDP"))
        require(fields.none { it.equals("multicast", true) || it.startsWith("interleaved", true) } && ',' !in transport)
        val ports = fields.filter { it.substringBefore('=').equals("client_port", true) }
        require(ports.size == 1)
        val match = requireNotNull(Regex("(\\d+)(?:-(\\d+))?").matchEntire(ports.single().substringAfter('=')))
        val rtp = match.groupValues[1].toInt(); require(rtp in 1..65535)
        val rtcp = match.groupValues[2].toIntOrNull()?.takeIf { it != 0 }
        require(rtcp == null || rtcp in 1..65535 && rtcp != rtp)
        return rtp to rtcp
    }
}
