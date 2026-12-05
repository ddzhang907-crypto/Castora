package com.echo.xcast.miracast.sink

import com.echo.xcast.miracast.transport.RtpPacket

enum class SinkDiscontinuity { PACKET_LOSS, SOURCE_RESET }
enum class SinkMilestone { TRANSPORT_READY, PROTOCOL_READY }
interface SinkMediaPort : AutoCloseable {
    val consumerReady: Boolean
    val debugEnabled: Boolean get() = false
    var diagnosticLost: Long
    var diagnosticEpoch: Long
    /** Borrowed bytes remain valid only during this callback; retain explicitly before storing. */
    fun offerPacket(packet: RtpPacket, receivedUs: Long)
    fun discontinuity(reason: SinkDiscontinuity)
    fun discardDiagnostics(): String = ""
}
interface SinkHost {
    val protectedPlaybackAvailable: Boolean get() = false
    suspend fun reserveProtectedMedia(media: SinkMediaPort, protection: com.echo.xcast.miracast.hdcp.HdcpReceiver) {
        error("Protected playback unavailable")
    }
    fun createMedia(requestKeyFrame: () -> Unit, recovery: (Boolean) -> Unit, diagnostic: (String) -> Unit): SinkMediaPort
    suspend fun awaitAdmission() {}
    suspend fun reserveMedia(media: SinkMediaPort)
    suspend fun progress(milestone: SinkMilestone, atMs: Long) {}
    suspend fun paused(value: Boolean) {}
    suspend fun ended(mediaSubmitted: Boolean) {}
}

data class SinkExtensions(val uibc: Boolean = false, val hdcp: Boolean = false, val rtcpDiagnostics: Boolean = false)
interface SinkStartup {
    val startedAtMs: Long
    fun nowMs(): Long
    fun remainingMs(): Long
    fun beginConnect(): Long
    fun connected()
    fun stage(name: String, atMs: Long = nowMs())
    fun report(result: String, force: Boolean = false)
}
class IpStartup(private val timeoutMs: Long = 30_000, private val diagnostic: (String) -> Unit = {}) : SinkStartup {
    override val startedAtMs = nowMs()
    override fun nowMs() = System.nanoTime() / 1_000_000
    override fun remainingMs() = (startedAtMs + timeoutMs - nowMs()).also { check(it > 0) { "IP session startup timed out" } }
    override fun beginConnect() = minOf(5000, remainingMs())
    override fun connected() { stage("tcp_connected") }
    override fun stage(name: String, atMs: Long) { diagnostic("stage=$name elapsedMs=${atMs - startedAtMs}") }
    override fun report(result: String, force: Boolean) { if (force) diagnostic("startup=$result") }
}
