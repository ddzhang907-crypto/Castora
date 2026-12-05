package com.echo.xcast.api

/** Diagnostic data never drives playback or crosses into a UI snapshot. */
data class StartupTraceContext(val sessionId: SessionId, val startupId: StartupId,
    val owner: SessionOwner, val mediaVersion: Long, val connectedAtMs: Long)

data class StartupSpan(val sessionId: SessionId, val operation: String, val queuedAtMs: Long,
    val startedAtMs: Long, val endedAtMs: Long, val thread: String = Thread.currentThread().name,
    val outcome: String = "ok")

data class StartupQuality(val sessionId: SessionId, val mediaVersion: Long, val playingAtMs: Long?,
    val observedMs: Long, val rebufferCount: Int, val rebufferMs: Long, val complete: Boolean)

interface StartupTraceSink {
    fun begin(context: StartupTraceContext) = Unit
    fun span(value: StartupSpan) = Unit
    fun quality(value: StartupQuality) = Unit
    /** Capture immutable media identity so retirement can report after a replacement starts. */
    fun forMedia(sessionId: SessionId, mediaVersion: Long): StartupTraceSink = this
    fun forget(sessionId: SessionId) = Unit
    companion object { val NONE = object : StartupTraceSink {} }
}

inline fun <T> StartupTraceSink.measure(sessionId: SessionId, operation: String,
    queuedAtMs: Long = System.nanoTime() / 1_000_000, block: () -> T): T {
    val start = System.nanoTime() / 1_000_000
    var outcome = "ok"
    try { return block() } catch (failure: Throwable) { outcome = "failed"; throw failure }
    finally { span(StartupSpan(sessionId, operation, queuedAtMs, start, System.nanoTime() / 1_000_000, outcome = outcome)) }
}
