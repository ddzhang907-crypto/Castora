package com.echo.xcast.miracast

import com.echo.xcast.api.StartupPolicy
import com.echo.xcast.common.MonotonicClock
import java.net.ConnectException
import java.net.SocketTimeoutException

internal enum class TcpConnectPolicy { LEGACY, SUSTAINED, FAST_RETRY }

/** One budget/diagnostic collector per P2P admission, shared across all address attempts. */
internal class MiracastStartup(
    override val startedAtMs: Long,
    val clock: MonotonicClock = MonotonicClock.SYSTEM,
    val policy: StartupPolicy = StartupPolicy(totalTimeoutMs = 180_000),
    private val diagnostic: (String) -> Unit = {},
    val tcpPolicy: TcpConnectPolicy = TcpConnectPolicy.FAST_RETRY,
) : com.echo.xcast.miracast.sink.SinkStartup {
    override fun nowMs() = clock.nowMs()
    val deadlineMs = startedAtMs + policy.totalTimeoutMs
    private val stages = linkedMapOf<String, Long>()
    private var firstConnectAt: Long? = null
    private var lastConnectAt = 0L
    private var lastConnectedAt: Long? = null
    private var hasConnected = false
    private var connectMs: Long? = null
    private var neighborReads = 0
    private var neighborReadMaxMs = 0L
    private var neighborFailures = 0
    private var attempts = 0
    private var nextReport = 0L
    private val failures = linkedMapOf<String, Int>()
    private var lastFailure: Exception? = null
    private var lastWindowMs = 0L
    private val nextAttemptReports = mutableMapOf<String, Long>()

    override fun remainingMs(): Long = (deadlineMs - clock.nowMs()).also {
        if (it <= 0) throw SocketTimeoutException("Miracast startup exceeded ${policy.totalTimeoutMs}ms")
    }
    @Synchronized override fun stage(name: String, atMs: Long) {
        // Keep the original timing in summaries without logging every intermediate step.
        stages.putIfAbsent(name, atMs - startedAtMs)
    }
    @Synchronized override fun beginConnect(): Long {
        val remaining = remainingMs()
        val now = clock.nowMs()
        if (firstConnectAt == null) firstConnectAt = now
        lastConnectAt = now
        lastConnectedAt = null
        attempts++
        stage("tcp_attempt")
        val elapsed = now - requireNotNull(firstConnectAt)
        // A short attempt is closed before the resolver retries with a new socket.
        // Bound this phase by both time and count, and never restart it after TCP succeeds.
        val window = when {
            tcpPolicy == TcpConnectPolicy.LEGACY -> connectWindow(elapsed).first
            tcpPolicy == TcpConnectPolicy.FAST_RETRY && !hasConnected &&
                elapsed < FAST_RETRY_DURATION_MS && attempts <= FAST_RETRY_MAX_ATTEMPTS ->
                minOf(FAST_RETRY_WINDOW_MS, FAST_RETRY_DURATION_MS - elapsed)
            else -> 1500L
        }
        lastWindowMs = minOf(window, remaining)
        return lastWindowMs
    }
    @Synchronized override fun connected() {
        hasConnected = true
        lastConnectedAt = clock.nowMs()
        connectMs = clock.nowMs() - lastConnectAt
        stage("tcp_connected")
        connectionReport("connected", force = true)
    }
    @Synchronized fun neighborRead(durationMs: Long, successful: Boolean) {
        neighborReads++
        neighborReadMaxMs = maxOf(neighborReadMaxMs, durationMs)
        if (!successful) neighborFailures++
    }
    @Synchronized fun retryDelayMs(): Long {
        val elapsed = firstConnectAt?.let { clock.nowMs() - it } ?: 0
        if (tcpPolicy == TcpConnectPolicy.LEGACY) return connectWindow(elapsed).second
        return when {
            elapsed >= 10_000 -> 1000L
            lastConnectedAt != null -> 250L
            lastFailure is SocketTimeoutException -> 50L
            lastFailure is ConnectException -> 100L
            else -> 250L
        }
    }
    @Synchronized fun failed(failure: Exception) {
        lastFailure = failure
        val reason = failure.javaClass.simpleName
        failures[reason] = (failures[reason] ?: 0) + 1
        connectionReport(reason)
        report("retry")
    }
    private fun connectionReport(result: String, force: Boolean = false) {
        val now = clock.nowMs()
        if (force || now >= (nextAttemptReports[result] ?: Long.MIN_VALUE)) {
            val rtsp = result != "connected" && lastConnectedAt != null
            diagnostic("${if (rtsp) "RTSP" else "TCP"} attempt=$attempts policy=$tcpPolicy result=$result " +
                "tMs=${now - startedAtMs} durationMs=${now - (if (rtsp) lastConnectedAt!! else lastConnectAt)} " +
                "connectTimeoutMs=$lastWindowMs " +
                "retryMs=${if (result == "connected") 0 else retryDelayMs()} failures=$failures")
            nextAttemptReports[result] = now + 30_000
        }
    }
    @Synchronized override fun report(result: String, force: Boolean) {
        val now = clock.nowMs()
        if (force || now >= nextReport) {
            diagnostic("startup result=$result elapsedMs=${now - startedAtMs} attempts=$attempts connectMs=$connectMs " +
                "neighborReads=$neighborReads neighborReadMaxMs=$neighborReadMaxMs neighborFailures=$neighborFailures " +
                "failures=$failures stages=$stages")
            nextReport = now + 30_000
        }
    }
    companion object {
        private const val FAST_RETRY_DURATION_MS = 2000L
        private const val FAST_RETRY_WINDOW_MS = 300L
        private const val FAST_RETRY_MAX_ATTEMPTS = 6

        fun connectWindow(elapsedMs: Long): Pair<Long, Long> = when {
            elapsedMs < 2000 -> 200L to 50L
            elapsedMs < 10_000 -> 500L to 250L
            else -> 1500L to 1000L
        }
        fun pollInterval(elapsedMs: Long): Long = when {
            elapsedMs < 3000 -> 100
            elapsedMs < 10_000 -> 250
            else -> 1000
        }
    }
}
