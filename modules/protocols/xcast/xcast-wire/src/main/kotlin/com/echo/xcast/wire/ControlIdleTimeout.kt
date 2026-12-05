package com.echo.xcast.wire

import java.net.SocketTimeoutException

/** Established control connections tolerate one complete idle window, never partial-byte progress. */
class ControlIdleTimeout(nowMs: Long, private val windowMs: Long = WINDOW_MS,
    private val changed: (State) -> Unit = {}) {
    enum class State { HEALTHY, SUSPECT, EXPIRED }
    @Volatile var state = State.HEALTHY
        private set
    private var receivedAtMs = nowMs

    init { require(windowMs in 1..Int.MAX_VALUE.toLong() / 2) }

    @Synchronized fun idleMs(nowMs: Long): Long = (nowMs - receivedAtMs).coerceAtLeast(0)

    @Synchronized fun remainingMs(nowMs: Long): Int {
        val elapsed = idleMs(nowMs)
        val next = when {
            state == State.EXPIRED || elapsed >= windowMs * 2 -> State.EXPIRED
            elapsed >= windowMs -> State.SUSPECT
            else -> State.HEALTHY
        }
        transition(next)
        if (next == State.EXPIRED) throw SocketTimeoutException("Control idle: two consecutive ${windowMs}ms windows")
        return ((if (next == State.SUSPECT) windowMs * 2 else windowMs) - elapsed).toInt()
    }

    @Synchronized fun received(nowMs: Long) {
        remainingMs(nowMs)
        receivedAtMs = nowMs
        transition(State.HEALTHY)
    }

    private fun transition(next: State) {
        if (state != next) { state = next; changed(next) }
    }

    companion object { const val WINDOW_MS = 30_000L }
}
