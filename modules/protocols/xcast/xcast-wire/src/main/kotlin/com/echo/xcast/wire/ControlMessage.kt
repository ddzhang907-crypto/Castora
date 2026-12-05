package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.VideoTiers

import kotlinx.serialization.json.*

data class ControlMessage(
    val type: String,
    val id: Long,
    val sessionId: String? = null,
    val body: JsonObject = JsonObject(emptyMap()),
    val version: Int = 1,
)

data class ReceiverHello(val deviceId: String, val name: String, val features: Set<String>, val sessionId: String,
    val media: MediaCapabilities? = null, val busy: Boolean = false,
    val videoMirror: Boolean = false, val playbackAudio: Boolean = false)

object XCastMessages {
    const val VERSION = 1
    val DISCOVERY_FEATURES: Set<String> = setOf("discovery")
    val NEGOTIATION_FEATURES: Set<String> = setOf("discovery", "negotiation")

    fun hello(id: Long, senderId: String, name: String, media: MediaCapabilities? = null,
        adaptiveBitrate: Boolean = false, performanceTiers: Boolean = false, realtimeV2: Boolean = false,
        extensions: Set<String> = emptySet()) = ControlMessage("HELLO", id, body = buildJsonObject {
        put("senderId", senderId); put("name", name)
        media?.let {
            put("features", JsonArray((NEGOTIATION_FEATURES + listOfNotNull("adaptiveBitrate".takeIf { adaptiveBitrate },
                "performanceTiers".takeIf { performanceTiers }, "realtimeV2".takeIf { realtimeV2 }) + extensions).map(::JsonPrimitive)))
            put("media", it.compatible().copy(video = it.compatible().video.filter(VideoTiers::legacy)).json())
            if (performanceTiers) put("performanceMedia", it.compatible().json())
            if (realtimeV2) put("realtimeMedia", it.json())
            if ("extendedVideo" in extensions) put("extendedVideoMedia", it.json(extended = true))
        }
    })

    fun caps(request: ControlMessage, deviceId: String, name: String, sessionId: String) =
        ControlMessage("CAPS", request.id, sessionId, buildJsonObject {
            put("deviceId", deviceId); put("name", name); put("role", "receiver")
            put("features", JsonArray(DISCOVERY_FEATURES.map(::JsonPrimitive)))
            put("videoMirror", false); put("playbackAudio", false)
        })

    fun error(request: ControlMessage, code: String) = ControlMessage("ERROR", request.id, request.sessionId,
        buildJsonObject { put("code", code); put("message", code)
            put("retryable", code in setOf("NOT_READY", "BUSY", "RESOURCE_EXHAUSTED", "TIMEOUT")) })

    fun receiver(message: ControlMessage, requestId: Long, expectedDeviceId: String? = null): ReceiverHello {
        require(message.version == VERSION && message.type == "CAPS" && message.id == requestId) { "Unexpected CAPS" }
        val deviceId = message.body.string("deviceId", 128)
        require(expectedDeviceId == null || deviceId == expectedDeviceId) { "Receiver identity changed" }
        require(message.body.string("role") == "receiver")
        val features = (message.body["features"] as? JsonArray)?.map {
            require(it is JsonPrimitive && it.isString && it.content.length <= 64)
            it.content
        }?.toSet() ?: error("Missing features")
        require("discovery" in features && features.size <= 16)
        return ReceiverHello(deviceId, message.body.string("name", 128), features,
            requireNotNull(message.sessionId).also { require(it.isNotBlank()) },
            if ("negotiation" in features) {
                if ("extendedVideo" in features && message.body["extendedVideoMedia"] != null)
                    MediaCapabilities.parse(message.body.obj("extendedVideoMedia"), extended = true)
                else MediaCapabilities.parse(message.body.obj("media"))
            } else null,
            if ("negotiation" in features) message.body.boolean("busy") else false,
            message.body.boolean("videoMirror"), message.body.boolean("playbackAudio"))
    }

}

fun JsonObject.string(key: String, maxLength: Int = 64): String {
    val value = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(value.isString && value.content.isNotBlank() && value.content.length <= maxLength) { "Invalid $key" }
    return value.content
}
