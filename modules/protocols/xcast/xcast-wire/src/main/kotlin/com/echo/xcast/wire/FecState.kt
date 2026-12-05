package com.echo.xcast.wire

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Optional TCP control; never changes the media generation or reference pictures. */
data class FecState(val generation: Int, val revision: Int, val enabled: Boolean) {
    init { require(generation > 0 && revision > 0) }
    fun json() = buildJsonObject {
        put("generation", generation); put("revision", revision); put("enabled", enabled)
    }
    companion object {
        fun parse(body: JsonObject) = FecState(body.int("generation", 1..Int.MAX_VALUE),
            body.int("revision", 1..Int.MAX_VALUE), body.boolean("enabled"))
    }
}
