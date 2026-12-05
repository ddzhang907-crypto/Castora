package com.echo.xcast.webcast.protocol

import kotlinx.serialization.json.*

/** Strict server-to-receiver shape check. Unknown fields cannot become alternate authentication paths. */
internal object WebcastWire {
    private val fields = mapOf(
        "registered" to setOf("receiverId", "token", "code", "expiresAt"),
        "pair-request" to setOf("sessionId", "generation"),
        "paired" to setOf("sessionId", "generation", "token"),
        "offer" to setOf("sessionId", "generation", "token", "sdp"),
        "ice" to setOf("sessionId", "generation", "token", "candidate", "sdpMid", "sdpMLineIndex"),
        "end" to setOf("sessionId", "generation", "token", "reason"),
        "signal-offline" to setOf("sessionId", "generation"),
        "error" to setOf("code"),
    )
    fun parse(raw: String): JsonObject? = runCatching {
        require(raw.toByteArray(Charsets.UTF_8).size <= 65_536)
        val json = Json.parseToJsonElement(raw).jsonObject
        val type = json.text("type", 32)
        require(json["version"] == JsonPrimitive(1)); json.text("requestId", 64)
        val expected = fields[type] ?: error("Unexpected server message")
        require(json.keys == expected + setOf("version", "type", "requestId"))
        if ("sessionId" in expected) json.text("sessionId", 128)
        if ("generation" in expected) require((json["generation"] as JsonPrimitive).let { !it.isString && (it.intOrNull ?: 0) > 0 })
        if ("token" in expected) json.text("token", 128)
        when (type) {
            "registered" -> {
                json.text("receiverId", 128)
                require(json["code"] == JsonNull || json.text("code", 8).matches(Regex("[0-9]{8}")))
                require(json["expiresAt"] == JsonNull || (json["expiresAt"] as JsonPrimitive).let { !it.isString && (it.longOrNull ?: -1) >= 0 })
            }
            "offer" -> json.text("sdp", 49_152)
            "ice" -> {
                if (json["candidate"] != JsonNull) json.text("candidate", 2048, allowEmpty = true)
                if (json["sdpMid"] != JsonNull) json.text("sdpMid", 64, allowEmpty = true)
                require(json["sdpMLineIndex"] == JsonNull || (json["sdpMLineIndex"] as JsonPrimitive).let { !it.isString && it.intOrNull in 0..8 })
            }
            "end" -> json.text("reason", 128)
            "error" -> require(json.text("code", 32) in setOf("INVALID_MESSAGE", "UNSUPPORTED_VERSION", "EXPIRED_CODE", "BUSY",
                "UNAUTHORIZED", "STALE_SESSION", "INVALID_STATE", "RATE_LIMITED", "SIGNAL_OVERFLOW", "UNSUPPORTED_MEDIA", "TIMEOUT"))
        }
        json
    }.getOrNull()
    private fun JsonObject.text(key: String, max: Int, allowEmpty: Boolean = false): String {
        val value = getValue(key) as JsonPrimitive
        require(value.isString && value.content.length in (if (allowEmpty) 0 else 1)..max)
        return value.content
    }
}
