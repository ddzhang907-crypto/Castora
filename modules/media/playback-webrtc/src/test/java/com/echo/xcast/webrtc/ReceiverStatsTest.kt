package com.echo.xcast.webrtc

import org.junit.Assert.*
import org.junit.Test

class ReceiverStatsTest {
    @Test fun exportsSelectedTupleInSenderOrientationWithoutSdpOrTokens() {
        val points = listOf(
            RtcStatsPoint("t", "transport", 1.0, mapOf("selectedCandidatePairId" to "p")),
            RtcStatsPoint("p", "candidate-pair", 1.0, mapOf("localCandidateId" to "l", "remoteCandidateId" to "r")),
            RtcStatsPoint("l", "local-candidate", 1.0, mapOf("address" to "10.0.0.2", "port" to 123, "protocol" to "udp")),
            RtcStatsPoint("r", "remote-candidate", 1.0, mapOf("address" to "10.0.0.1", "port" to 456, "protocol" to "udp")),
        )
        val tuple = ReceiverStats().selectedPair(points)!!
        assertEquals("10.0.0.1", tuple["localAddress"])
        assertEquals(456, tuple["localPort"])
        assertEquals(123, tuple["remotePort"])
        assertNull(ReceiverStats().selectedPair(points.dropLast(1)))
    }
    private fun point(time: Double, id: String = "video", delay: Double = 1.0, count: Long = 10) =
        RtcStatsPoint(id, "inbound-rtp", time, mapOf("kind" to "video", "jitterBufferDelay" to delay,
            "jitterBufferEmittedCount" to count, "framesDecoded" to count, "totalDecodeTime" to delay / 10))

    @Test fun usesIntervalCountersAndExplicitMissingValues() {
        val stats = ReceiverStats()
        assertNull(stats.sample(listOf(point(1_000_000.0))).single()["jitterBufferMs"])
        val sample = stats.sample(listOf(point(2_000_000.0, delay = 1.2, count = 20))).single()
        assertEquals(20.0, sample["jitterBufferMs"] as Double, 0.001)
        assertEquals(2.0, sample["decodeMs"] as Double, 0.001)
        assertEquals(10.0, sample["decodedFps"] as Double, 0.001)
        assertNull(sample["concealedSamples"])
    }
    @Test fun resetsOnCounterResetSsrcChangeAndLongGap() {
        val stats = ReceiverStats()
        stats.sample(listOf(point(1_000_000.0)))
        assertNull(stats.sample(listOf(point(2_000_000.0, count = 1))).single()["jitterBufferMs"])
        assertNull(stats.sample(listOf(point(3_000_000.0, id = "new"))).single()["jitterBufferMs"])
        assertNull(stats.sample(listOf(point(10_000_000.0, id = "new", count = 20))).single()["jitterBufferMs"])
    }
    @Test fun cachedReportsAndZeroEmissionsAreNotZeroDelay() {
        val stats = ReceiverStats()
        stats.sample(listOf(point(1_000_000.0)))
        assertNull(stats.sample(listOf(point(1_000_000.0))).single()["jitterBufferMs"])
        assertNull(stats.sample(listOf(point(2_000_000.0))).single()["jitterBufferMs"])
    }
}
