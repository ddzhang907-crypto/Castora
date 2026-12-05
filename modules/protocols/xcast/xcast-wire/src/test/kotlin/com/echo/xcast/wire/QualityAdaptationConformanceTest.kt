package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.AdaptiveVideoTier
import com.echo.xcast.wire.adaptive.MediaLoad
import com.echo.xcast.wire.adaptive.PacketTiming
import com.echo.xcast.wire.adaptive.RealtimeRateController
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** These scenario inputs and outcome bounds are also run by the Windows native tests. */
class QualityAdaptationConformanceTest {
    private val traces = Json.parseToJsonElement(File(System.getProperty("xcast.repositoryRoot"), "tests/fixtures/xcast/quality-adaptation.json").readText()).jsonObject

    private fun replay(row: JsonObject, sample: (Long, String, Long) -> String?) {
        var ms = 0L
        var decision: String? = null
        loop@ for (phase in row.getValue("phases").jsonArray) {
            val p = phase.jsonArray
            for (offset in 100L..p[0].jsonPrimitive.long step 100) {
                ms += 100
                decision = sample(ms, p[1].jsonPrimitive.content, offset)
                if (decision != null) break@loop
            }
        }
        val name = row.getValue("name").jsonPrimitive.content
        assertEquals(name, row["reason"]?.jsonPrimitive?.content, decision?.substringBefore(' '))
        if (decision != null) assertTrue("$name at $ms", ms in row.getValue("earliestMs").jsonPrimitive.long..row.getValue("latestMs").jsonPrimitive.long)
    }

    @Test fun sharedRateRecoveryScenarios() {
        for (value in traces.getValue("rate").jsonArray) {
            val c = RealtimeRateController(1, 500_000, 16_000_000, 8_000_000, 0, adaptiveTransport = true)
            replay(value.jsonObject) { ms, kind, offset ->
                val now = ms * 1000
                if (kind != "missing") {
                    val loss = if (kind == "loss") 20 else 0
                    val queue = when (kind) { "receiver" -> 100_000L; "receiver_draining" -> 1_000_000 - offset * 100; else -> 1000L }
                    val rtt = when { kind.startsWith("rtt") -> 250_000L; kind == "loss" -> 100_000L; else -> 8000L }
                    c.feedback(NetworkFeedback(1, ms, 100, 100, (100 - loss).toLong(), 100_000,
                        ingress = ReceivePressure(queue, 0, 0, true)), now, rtt)
                    val excess = when { kind.startsWith("rtt") -> 120_000L; kind == "deep" || kind == "draining" -> 400_000L; else -> 0L }
                    c.timing(PacketTiming(0.0, excess, if (kind.startsWith("rtt") && kind != "rtt_delivered") 4_000_000 else 10_000_000, 40,
                        now - 500_000, now - 1000, windowUs = 500_000,
                        delayGrowthUs = if (kind == "draining") -20_000 else 0,
                        sentBps = if (kind == "rtt_unknown") 0 else 10_000_000), now)
                }
                c.tick(now, 0, 60, 8_000_000)?.also { assertEquals(7_200_000, it.bitrate) }?.reason
            }
        }
    }

    @Test fun sharedTierRecoveryScenarios() {
        val caps = MediaCapabilities(VideoTierSpec.entries.filter { it.width <= 1920 }.map {
            VideoMode("hardware", it.width, it.height, it.fps, 500_000, 16_000_000, level = VideoTiers.level(it.width, it.height, it.fps))
        })
        val ladder = VideoTiers.ladder(caps, caps, 1920, 1080, VideoPreference.DETAIL)
        assertEquals(4, ladder.size)
        for (value in traces.getValue("tier").jsonArray) {
            val row = value.jsonObject
            val initial = row["initial"]?.jsonPrimitive?.int ?: 0
            val c = AdaptiveVideoTier(ladder, 0, initial = VideoTierSpec.entries.filter { it.width <= 1920 }[initial])
            var decoded = 0L
            replay(row) { ms, kind, _ ->
                if (kind != "stall") decoded += 6
                val rate = if (kind.startsWith("low")) 500_000 else 8_000_000
                c.observe(MediaLoad(ms * 1000, rate, 8_000_000, 60, 0,
                    if (kind.endsWith("pressure")) 250_000 else 0, 0.0, if (kind == "missing") 1_500_000 else 0,
                    networkCongested = false, networkHealthy = false, decodedFrames = decoded, playbackFresh = true,
                    feedbackSerial = ms, expectedPackets = ms * 3, receivedPackets = ms * 3,
                    playbackSerial = ms, playbackWindowMs = 100))?.also {
                        assertEquals(initial + 1, it.index)
                        assertNull(c.observe(MediaLoad(ms * 1000 + 100_000, rate, 8_000_000, 60, 0, 0, 0.0, 0)))
                    }?.reason
            }
        }
    }
    @Test fun sharedExtendedTierRecoveryScenarios() {
        for (mime in listOf("video/avc", "video/hevc")) {
            val caps = MediaCapabilities(VideoTierSpec.entries.map {
                VideoMode("hardware", it.width, it.height, it.fps, 500_000, 64_000_000, profile = if (mime == "video/hevc") 1 else 66, mime = mime,
                    level = VideoTiers.level(it.width, it.height, it.fps, mime))
            })
            val ladder = VideoTiers.ladder(caps, caps, 3840, 2160, VideoPreference.DETAIL)
            assertEquals(8, ladder.size)
            for (value in traces.getValue("extendedTier").jsonArray) {
                val row = value.jsonObject
                val initial = row["initial"]?.jsonPrimitive?.int ?: 0
                val c = AdaptiveVideoTier(ladder, 0, initial = VideoTierSpec.entries[initial])
                var decoded = 0L
                replay(row) { ms, kind, _ ->
                    if (kind != "stall") decoded += 6
                    val rate = if (kind.startsWith("low")) 500_000 else 64_000_000
                    c.observe(MediaLoad(ms * 1000, rate, 64_000_000, 60, 0,
                        if (kind.endsWith("pressure")) 250_000 else 0, 0.0, if (kind == "missing") 1_500_000 else 0,
                        networkCongested = false, networkHealthy = false, decodedFrames = decoded, playbackFresh = true,
                        feedbackSerial = ms, expectedPackets = ms * 3, receivedPackets = ms * 3,
                        playbackSerial = ms, playbackWindowMs = 100))?.also {
                            assertEquals(initial + 1, it.index)
                            assertNull(c.observe(MediaLoad(ms * 1000 + 100_000, rate, 64_000_000, 60, 0, 0, 0.0, 0)))
                        }?.reason
                }
            }
        }
    }
}
