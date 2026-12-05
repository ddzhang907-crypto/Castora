package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.miracast.sink.SinkUibc
import com.echo.xcast.miracast.wire.UibcEvent

/** Captures a connection, never a current-focus lookup. Publication and every send revalidate ownership. */
internal class MiracastInputLease(private val input: SinkUibc, private val dimensions: () -> Pair<Int, Int>?,
    private val current: () -> Boolean) : RemoteInputLease {
    @Volatile private var closed = false
    private val keys = mutableSetOf<Int>()
    private var modifiers = 0
    override val valid get() = !closed && input.connected && current()
    @Synchronized override fun send(event: RemoteInput): Boolean {
        if (!valid) { close(); return false }
        val wire = when (event) {
            is RemoteInput.Key -> {
                if (event.usage in 224..231) {
                    val bit = 1 shl (event.usage - 224)
                    modifiers = if (event.pressed) modifiers or bit else modifiers and bit.inv()
                } else {
                    if (event.usage !in 4..223) return false
                    if (event.pressed) { if (keys.size == 6 && event.usage !in keys) { close(); return false }; keys += event.usage }
                    else keys -= event.usage
                }
                UibcEvent.Keyboard(modifiers, keys.toSet())
            }
            is RemoteInput.Pointer -> {
                if (event.action !in 0..2 || !event.x.isFinite() || !event.y.isFinite() || event.x !in 0f..1f || event.y !in 0f..1f) return false
                val size = dimensions() ?: return false
                UibcEvent.Pointer(event.action, (event.x * size.first).toInt().coerceIn(0, size.first - 1),
                    (event.y * size.second).toInt().coerceIn(0, size.second - 1))
            }
            is RemoteInput.Scroll -> UibcEvent.Scroll(event.horizontal, event.amount.coerceIn(-8191, 8191))
            else -> return false
        }
        return input.offer(wire).also { if (!it) close() }
    }
    @Synchronized override fun close() { if (!closed) { closed = true; input.deactivate(); keys.clear(); modifiers = 0 } }
}
