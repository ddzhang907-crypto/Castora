package com.echo.xcast.wire

import kotlinx.serialization.json.*

/** Fractions refer to the entire encoded visible image, not the receiver's View. */
data class InputPoint(val id: Int, val x: Float, val y: Float) {
    init { require(id in 0..31 && x.isFinite() && y.isFinite() && x in 0f..1f && y in 0f..1f) }
    fun json() = buildJsonObject { put("id", id); put("x", x); put("y", y) }
}

data class InputCapabilities(val mode: String, val maxContacts: Int, val keyboard: Boolean,
    val mouse: Boolean, val actions: Set<String> = emptySet()) {
    init {
        require(mode == "touch" && !keyboard && !mouse)
        require(maxContacts in 1..10)
        require(actions.all { it in setOf("back", "home", "recents") })
    }
    fun json() = buildJsonObject {
        put("mode", mode); put("maxContacts", maxContacts); put("keyboard", keyboard); put("mouse", mouse)
        put("actions", JsonArray(actions.sorted().map(::JsonPrimitive)))
    }
    companion object {
        fun parse(j: JsonObject) = InputCapabilities(j.string("mode"), j.int("maxContacts", 0..10),
            j.boolean("keyboard"), j.boolean("mouse"), (j["actions"] as JsonArray).map {
                require(it is JsonPrimitive && it.isString); it.content
            }.toSet())
    }
}

data class InputGeometry(val revision: Long, val videoWidth: Int, val videoHeight: Int,
    val width: Int, val height: Int, val rotation: Int = 0, val display: Int = 0,
    val left: Int = 0, val top: Int = 0) {
    init {
        require(revision > 0 && listOf(videoWidth, videoHeight, width, height).all { it in 1..32768 })
        require(rotation in setOf(0, 90, 180, 270) && display >= 0)
    }
    fun json() = buildJsonObject {
        put("revision", revision); put("videoWidth", videoWidth); put("videoHeight", videoHeight)
        put("width", width); put("height", height); put("rotation", rotation); put("display", display)
        put("left", left); put("top", top)
    }
    fun map(point: InputPoint): Pair<Float, Float> =
        (left + point.x * (width - 1)) to (top + point.y * (height - 1))
    companion object {
        fun parse(j: JsonObject) = InputGeometry(j.positiveLong("revision"), j.int("videoWidth"),
            j.int("videoHeight"), j.int("width"), j.int("height"), j.int("rotation"), j.int("display"),
            j.int("left", Int.MIN_VALUE..Int.MAX_VALUE), j.int("top", Int.MIN_VALUE..Int.MAX_VALUE))
    }
}

/** Only Android touch and explicit navigation are accepted on this extension. */
data class InputEvent(val kind: String, val action: String = "", val points: List<InputPoint> = emptyList(),
    val changedId: Int = 0) {
    init {
        require(kind in setOf("touch", "action", "reset"))
        require(points.size <= 10 && points.map { it.id }.distinct().size == points.size)
        when (kind) {
            "touch" -> {
                require(action in setOf("down", "move", "up", "cancel"))
                require(action == "cancel" || points.isNotEmpty())
                require(action !in setOf("down", "up") || points.any { it.id == changedId })
            }
            "action" -> require(action in setOf("back", "home", "recents"))
        }
    }
    val coalescible get() = kind == "touch" && action == "move"
    fun json() = buildJsonObject {
        put("kind", kind)
        if (kind != "reset") put("action", action)
        if (kind == "touch") {
            put("points", JsonArray(points.map { it.json() })); put("changedId", changedId)
        }
    }
    companion object {
        fun parse(j: JsonObject): InputEvent = when (val kind = j.string("kind")) {
            "touch" -> {
                val points = (j["points"] as JsonArray).also { require(it.size <= 10) }.map {
                    val p = it.jsonObject
                    fun fraction(k: String): Float {
                        val v = p[k] as JsonPrimitive; require(!v.isString)
                        return v.float.also { f -> require(f.isFinite() && f in 0f..1f) }
                    }
                    InputPoint(p.int("id", 0..31), fraction("x"), fraction("y"))
                }
                InputEvent(kind, j.string("action"), points, j.int("changedId", 0..31))
            }
            "action" -> InputEvent(kind, j.string("action"))
            "reset" -> InputEvent(kind)
            else -> error("Unsupported input kind")
        }
    }
}

/** Validate before injecting; a move/release cannot invent contacts. */
class InputSequence(private val capabilities: InputCapabilities) {
    private val contacts = mutableSetOf<Int>()
    fun reset() { contacts.clear() }
    fun accept(event: InputEvent) {
        when (event.kind) {
            "reset" -> reset()
            "touch" -> {
                require(event.points.size <= capabilities.maxContacts)
                val ids = event.points.map { it.id }.toSet()
                when (event.action) {
                    "down" -> { require(event.changedId !in contacts && ids == contacts + event.changedId); contacts += event.changedId }
                    "move" -> require(contacts.isNotEmpty() && ids == contacts)
                    "up" -> { require(event.changedId in contacts && ids == contacts); contacts -= event.changedId }
                    "cancel" -> contacts.clear()
                }
            }
            "action" -> require(event.action in capabilities.actions)
        }
    }
}

fun JsonObject.positiveLong(key: String): Long {
    val p = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(!p.isString)
    return p.long.also { require(it > 0) }
}
