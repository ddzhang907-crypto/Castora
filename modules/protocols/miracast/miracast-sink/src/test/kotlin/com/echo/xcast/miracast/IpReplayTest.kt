package com.echo.xcast.miracast

import com.echo.xcast.miracast.lab.HeadlessSink
import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.source.*
import com.echo.xcast.miracast.wire.ResolvedLink
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class IpReplayTest {
    private val root = File(System.getProperty("xcast.repository"))
    @Test fun syntheticHighProfilePassesRealTcpUdpWithRtcp() = replay(File(root, "modules/media/media-ts/src/test/resources/high-bframes.ts"))
    @Test fun realCapturePassesTheSameProductionRuntimeWhenAvailable() {
        val file = File(root, "captures/miracast/2026-10-15-v810/replay.ts")
        org.junit.Assume.assumeTrue(file.exists())
        replay(file)
    }
    private fun replay(file: File) = runBlocking {
        val recording = RecordedTs.inspect(file)
        // Enough wall time for RR, without changing any media byte/PCR/PTS.
        val duration = recording.entries.last().atUs.coerceAtLeast(1)
        val accelerated = recording.copy(entries = recording.entries.map { it.copy(atUs = it.atUs * 2_000_000 / duration) })
        val target = File(root, "build/miracast-jvm/received-test.ts").apply { parentFile.mkdirs() }
        val host = HeadlessSink(target)
        val ip = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0).use { it.localPort }
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val source = SourceSession(recording.config(), { RecordedTsProducer(accelerated) }, { kind, detail -> events += "$kind $detail" })
        val sink = SinkSession(ip, ip, port, host, { events += it })
        try { withTimeout(20_000) {
            val sending = async(Dispatchers.IO) { source.run(ResolvedLink(ip, ip, port)) }
            source.state.first { it.stage == Stage.LISTENING }
            val result = withContext(Dispatchers.IO) { sink.run() }
            if (result is WfdConnectionResult.RetryableFailure) throw result.cause
            sending.await()
        } } finally { source.stop(); sink.close() }
        assertArrayEquals(file.readBytes(), target.readBytes())
        assertTrue(events.toString(), events.any { it.contains("recording_drained") })
        assertTrue(host.report(), host.report().contains(recording.sha256))
        assertTrue("RTCP RR missing", events.any { it.startsWith("rtcp_rr") })
        assertEquals(100, recording.video.profile)
        fun frames(role: String, direction: String) = events
            .filter { "RTSP wire role=$role " in it && "dir=$direction " in it }
            .groupBy { it.substringAfter(" connection=").substringBefore(" dir=") }
            .values.map { parts -> parts.joinToString("") { it.substringAfter(" data=") } }
        val sourceSent = frames("SOURCE", "tx")
        val sourceReceived = frames("SOURCE", "rx")
        assertTrue(sourceSent.any { it.startsWith("SET_PARAMETER ") && "wfd_video_formats:" in it })
        assertTrue(sourceSent.any { it.startsWith("TEARDOWN ") })
        assertEquals(sourceSent, frames("SINK", "rx"))
        assertEquals(sourceReceived, frames("SINK", "tx"))
    }
}
