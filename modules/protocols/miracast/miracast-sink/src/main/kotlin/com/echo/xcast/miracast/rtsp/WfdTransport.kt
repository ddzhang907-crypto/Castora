package com.echo.xcast.miracast.rtsp

import java.util.Locale

/** Parse the selected UDP transport, not substrings in unrelated vendor/RTCP parameters. */
data class WfdTransport(val rtpPort: Int?, val rtcpPort: Int?) {
    companion object {
        fun parse(value: String): WfdTransport {
            val fields = fields(value)
            val profile = fields.first().uppercase(Locale.ROOT)
            require(profile == "RTP/AVP" || profile == "RTP/AVP/UDP") {
                "Unsupported SETUP transport protocol: ${fields.first().take(128)}"
            }
            val parameters = linkedMapOf<String, String>()
            fields.drop(1).filter { it.isNotEmpty() }.forEach { field ->
                val name = field.substringBefore('=').trim().lowercase(Locale.ROOT)
                require(name.isNotEmpty() && !parameters.containsKey(name)) { "Invalid or duplicate SETUP transport parameter: $name" }
                parameters[name] = field.substringAfter('=', "").trim().removeSurrounding("\"")
            }
            require("multicast" !in parameters) { "Multicast SETUP transport is unavailable" }
            require("interleaved" !in parameters) { "Interleaved SETUP transport is unavailable" }
            val ports = parameters["server_port"] ?: return WfdTransport(null, null)
            val match = requireNotNull(Regex("(\\d+)(?:\\s*-\\s*(\\d+))?").matchEntire(ports)) {
                "Invalid SETUP server_port: ${ports.take(128)}"
            }
            fun port(index: Int): Int? {
                val text = match.groupValues[index]
                if (text.isEmpty()) return null
                val number = text.toIntOrNull()
                require(number != null && number in 0..65535) { "Invalid SETUP server port: ${text.take(128)}" }
                // Some sources omit RTCP or return zero. Learn absent ports from validated UDP packets.
                return number.takeIf { it != 0 }
            }
            return WfdTransport(port(1), port(2))
        }

        private fun fields(value: String): List<String> {
            val result = mutableListOf<String>()
            var start = 0
            var quoted = false
            var escaped = false
            value.forEachIndexed { index, char ->
                when {
                    escaped -> escaped = false
                    quoted && char == '\\' -> escaped = true
                    char == '"' -> quoted = !quoted
                    !quoted && char == ',' -> throw IllegalArgumentException("SETUP must select a single transport")
                    !quoted && char == ';' -> { result += value.substring(start, index).trim(); start = index + 1 }
                }
            }
            require(!quoted) { "Unterminated SETUP transport parameter" }
            result += value.substring(start).trim()
            return result
        }
    }
}
