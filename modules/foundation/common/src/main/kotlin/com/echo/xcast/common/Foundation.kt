package com.echo.xcast.common

fun interface MonotonicClock {
    fun nowMs(): Long
    companion object { val SYSTEM = MonotonicClock { System.nanoTime() / 1_000_000 } }
}

fun interface LogSink {
    fun write(tag: String, message: String, error: Throwable?)
    companion object { val NONE = LogSink { _, _, _ -> } }
}
