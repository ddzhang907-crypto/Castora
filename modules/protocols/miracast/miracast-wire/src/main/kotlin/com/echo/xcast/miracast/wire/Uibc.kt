package com.echo.xcast.miracast.wire

import java.nio.ByteBuffer

data class UibcCapabilities(val mouse: Boolean = false, val touch: Boolean = false,
    val keyboard: Boolean = false, val port: Int? = null) {
    init { require(port == null || port in 1..65535) }
    val available get() = mouse || touch || keyboard
    fun intersect(other: UibcCapabilities) = copy(mouse = mouse && other.mouse, touch = touch && other.touch,
        keyboard = keyboard && other.keyboard)
    fun encode(): String = if (!available) "none" else
        "input_category_list=${listOfNotNull(if (mouse || touch) "GENERIC" else null, if (keyboard) "HIDC" else null).joinToString(", ")}; " +
        "generic_cap_list=${listOfNotNull(if (mouse) "Mouse" else null, if (touch) "SingleTouch" else null).joinToString(", ").ifEmpty { "none" }}; " +
        "hidc_cap_list=${if (keyboard) "Keyboard/USB" else "none"}; port=${port ?: "none"}"
    companion object {
        val NONE = UibcCapabilities()
        val SUPPORTED = UibcCapabilities(true, true, true)
        fun parse(value: String): UibcCapabilities {
            if (value.trim() == "none") return NONE
            require(value.length <= 2048)
            val fields = linkedMapOf<String, String>()
            value.split(';').forEach { field ->
                require('=' in field)
                require(fields.put(field.substringBefore('=').trim(), field.substringAfter('=').trim()) == null)
            }
            fun list(key: String) = requireNotNull(fields[key]).split(',').map(String::trim).toSet()
            val categories = list("input_category_list")
            val generic = list("generic_cap_list"); val hidc = list("hidc_cap_list")
            val port = requireNotNull(fields["port"]).let { if (it == "none") null else it.toInt() }
            return UibcCapabilities("GENERIC" in categories && "Mouse" in generic,
                "GENERIC" in categories && "SingleTouch" in generic, "HIDC" in categories && "Keyboard/USB" in hidc, port)
        }
    }
}

sealed interface UibcEvent {
    /** USB boot keyboard state, not Android key codes. */
    data class Keyboard(val modifiers: Int, val usages: Set<Int>) : UibcEvent {
        init { require(modifiers in 0..255 && usages.size <= 6 && usages.all { it in 4..231 }) }
    }
    data class Pointer(val action: Int, val x: Int, val y: Int) : UibcEvent {
        init { require(action in 0..2 && x in 0..65535 && y in 0..65535) }
    }
    data class Scroll(val horizontal: Boolean, val amount: Int) : UibcEvent {
        init { require(amount in -8191..8191) }
    }
}

object UibcCodec {
    const val MAX_FRAME = 4096
    fun encode(event: UibcEvent): ByteArray {
        val body = when (event) {
            is UibcEvent.Keyboard -> ByteBuffer.allocate(13).put(1).put(0).put(0).putShort(8)
                .put(event.modifiers.toByte()).put(0).apply {
                    event.usages.sorted().forEach { put(it.toByte()) }; repeat(6 - event.usages.size) { put(0) }
                }.array()
            is UibcEvent.Pointer -> ByteBuffer.allocate(9).put(event.action.toByte()).putShort(6).put(1).put(0)
                .putShort(event.x.toShort()).putShort(event.y.toShort()).array()
            is UibcEvent.Scroll -> ByteBuffer.allocate(5).put(if (event.horizontal) 7 else 6).putShort(2)
                .putShort((0x4000 or (if (event.amount > 0) 0x2000 else 0) or kotlin.math.abs(event.amount)).toShort()).array()
        }
        val length = (4 + body.size + 1) / 2 * 2
        return ByteBuffer.allocate(length).put(0).put(if (event is UibcEvent.Keyboard) 1 else 0)
            .putShort(length.toShort()).put(body).array()
    }
    fun decode(frame: ByteArray): List<UibcEvent> {
        fun u(i: Int) = frame[i].toInt() and 255
        fun word(i: Int) = (u(i) shl 8) or u(i + 1)
        require(frame.size in 4..MAX_FRAME && frame.size % 2 == 0)
        require(u(0) and 0xe0 == 0 && word(2) == frame.size)
        val category = u(1) and 15
        require(category in 0..1)
        var p = if (u(0) and 16 != 0) 6 else 4
        require(p < frame.size)
        val events = ArrayList<UibcEvent>()
        while (p < frame.size) {
            if (p == frame.lastIndex) { require(u(p) == 0); break }
            if (category == 0) {
                require(p + 3 <= frame.size)
                val type = u(p); val length = word(p + 1); p += 3
                require(p + length <= frame.size)
                when (type) {
                    0, 1, 2 -> {
                        require(length == 6 && u(p) == 1 && u(p + 1) == 0)
                        events += UibcEvent.Pointer(type, word(p + 2), word(p + 4))
                    }
                    6, 7 -> {
                        require(length == 2)
                        val value = word(p); require(value ushr 14 == 1) // Mouse notches only.
                        events += UibcEvent.Scroll(type == 7, (value and 8191) * if (value and 8192 != 0) 1 else -1)
                    }
                    else -> error("Unnegotiated UIBC generic input")
                }
                p += length
            } else {
                require(p + 5 <= frame.size && u(p) == 1 && u(p + 1) == 0 && u(p + 2) == 0)
                val length = word(p + 3); p += 5
                require(length == 8 && p + length <= frame.size && u(p + 1) == 0)
                val usages = (2..7).map { u(p + it) }.filter { it != 0 }
                require(usages.distinct().size == usages.size)
                events += UibcEvent.Keyboard(u(p), usages.toSet()); p += length
            }
        }
        require(events.isNotEmpty())
        return events
    }
}

/** Incremental TCP framing with one fixed-size allocation and no retained caller buffers. */
class UibcFramer {
    private val pending = ByteArray(UibcCodec.MAX_FRAME)
    private var used = 0
    fun feed(bytes: ByteArray, size: Int = bytes.size): List<UibcEvent> {
        require(size in 0..bytes.size)
        val events = ArrayList<UibcEvent>()
        for (i in 0 until size) {
            require(used < pending.size); pending[used++] = bytes[i]
            if (used >= 4) {
                val length = ((pending[2].toInt() and 255) shl 8) or (pending[3].toInt() and 255)
                require(length in 4..pending.size && length % 2 == 0)
                if (used == length) { events += UibcCodec.decode(pending.copyOf(used)); used = 0 }
            }
        }
        return events
    }
}

interface UibcInputHandler {
    val capabilities: UibcCapabilities
    fun accept(event: UibcEvent)
    /** Release locally held keys/touches, including on abrupt EOF. Must be repeatable. */
    fun reset()
    companion object { val NONE = object : UibcInputHandler {
        override val capabilities = UibcCapabilities.NONE
        override fun accept(event: UibcEvent) = Unit
        override fun reset() = Unit
    } }
}
