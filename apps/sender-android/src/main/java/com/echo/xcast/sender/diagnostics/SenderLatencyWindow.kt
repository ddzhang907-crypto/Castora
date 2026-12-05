package com.echo.xcast.sender.diagnostics

/** Worker-owned, bounded diagnostics. Sorting only happens in the five-second report. */
internal class SenderLatencyWindow {
    private val values = LongArray(256)
    private var size = 0
    private var cursor = 0
    fun add(us: Long) {
        if (us < 0) return
        values[cursor] = us
        cursor = (cursor + 1) % values.size
        size = minOf(size + 1, values.size)
    }
    fun summary(): String {
        if (size == 0) return "unknown"
        val sorted = values.copyOf(size).apply { sort() }
        return "n=$size,p50=${sorted[(size * 50 + 99) / 100 - 1]},p95=${sorted[(size * 95 + 99) / 100 - 1]}"
    }
}
