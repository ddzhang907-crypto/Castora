package com.echo.xcast.input

import java.util.ArrayDeque
import kotlinx.serialization.json.*

/** Only consecutive moves for the same lease and geometry may replace one another. */
internal class InputMessageQueue(private val capacity: Int = 64) {
    private val items = ArrayDeque<Pair<String, JsonObject>>()
    @Synchronized fun offer(type: String, body: JsonObject): Boolean {
        val last = items.peekLast()
        val event = body["event"] as? JsonObject
        if (type == "EVENT" && event?.get("action") == JsonPrimitive("move") && last?.first == type &&
            last.second["lease"] == body["lease"] && last.second["geometry"] == body["geometry"] &&
            (last.second["event"] as? JsonObject)?.get("action") == JsonPrimitive("move") &&
            (last.second["event"] as? JsonObject)?.get("kind") == event["kind"]) items.removeLast()
        if (items.size >= capacity) return false
        items.addLast(type to body)
        return true
    }
    @Synchronized fun poll(): Pair<String, JsonObject>? = items.pollFirst()
    @Synchronized fun clear() = items.clear()
}
