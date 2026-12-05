package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTiers
import com.echo.xcast.wire.transport.VideoAccessUnit
import com.echo.xcast.wire.transport.VideoPacketizer
import com.echo.xcast.wire.transport.VideoReassembler
import com.echo.xcast.wire.transport.VideoRtp

import java.io.File
import java.util.Base64
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ExtendedVideoTest {
    private val fixture = Json.parseToJsonElement(File(System.getProperty("xcast.repositoryRoot"), "tests/fixtures/xcast/hevc-main-4k60.json").readText()).jsonObject
    private fun encoded(name: String) = fixture.getValue(name).jsonPrimitive.content
    private fun nal(name: String) = Base64.getDecoder().decode(encoded(name))
    private val mode = VideoMode("hardware", 3840, 2160, 60, 500_000, 40_000_000, 1, 153, "video/hevc")
    private fun config() = MediaConfig(1, 5000, VideoConfig(3840, 2160, 60, 20_000_000, 7, 0,
        encoded("sps"), encoded("pps"), 1, 153, "video/hevc", encoded("vps")), null,
        performanceTiers = true, realtimeV2 = true, extendedVideo = true)

    @Test fun legacyCapabilityShapeNeverContainsExtendedModes() {
        val caps = MediaCapabilities(listOf(mode, VideoMode("avc", 1280, 720, 30, 500_000, 6_000_000)), true)
        assertEquals(1, MediaCapabilities.parse(caps.json()).video.size)
        assertEquals(caps, MediaCapabilities.parse(caps.json(extended = true), extended = true))
        assertEquals(2, MediaCapabilities.parse(caps.json(extended = true), extended = true).video.size)
        assertThrows(IllegalArgumentException::class.java) { MediaCapabilities.parse(caps.json(extended = true)) }
    }
    @Test fun hevcConfigRequiresExtensionMatchingSpsAndVps() {
        val value = config()
        assertEquals(value, MediaConfig.parse(value.json()))
        assertThrows(IllegalArgumentException::class.java) { MediaConfig.parse(value.copy(extendedVideo = false).json()) }
        assertThrows(IllegalArgumentException::class.java) { HevcParameters.validate(value.video.copy(width = 1920)) }
        assertThrows(IllegalArgumentException::class.java) { HevcParameters.validate(value.video.copy(vps = null)) }
        for (size in 0 until 10) assertThrows(IllegalArgumentException::class.java) { HevcParameters.sps(nal("sps").copyOf(size)) }
    }
    @Test fun goldenRfc7798FragmentsRoundTripAcrossWrapAndReorder() {
        val nals = listOf("vps", "sps", "pps", "irap").map(::nal)
        val packets = mutableListOf<ByteArray>()
        VideoPacketizer(7, 65534, mime = "video/hevc").packetize(nals, 0xfffffff0, packets::add)
        val expected = fixture.getValue("rtp").jsonArray.map { Base64.getDecoder().decode(it.jsonPrimitive.content) }
        assertEquals(expected.size, packets.size)
        packets.zip(expected).forEach { (a, b) -> assertArrayEquals(b, a) }
        val frames = mutableListOf<VideoAccessUnit>()
        val receiver = VideoReassembler(7, { fail("Unexpected HEVC loss") }, frames::add).apply { mime = "video/hevc" }
        listOf(1, 0, 1, 3, 2, 4).forEachIndexed { at, i -> receiver.receive(packets[i], packets[i].size, at * 1000L) }
        receiver.tick(25_000)
        assertEquals(1, frames.size); assertTrue(frames.single().keyFrame)
        assertArrayEquals(nals.fold(byteArrayOf()) { all, n -> all + byteArrayOf(0, 0, 0, 1) + n }, frames.single().bytes)
    }
    @Test fun uhdPreferenceDoesNotUpscaleAndCodecStaysFixedDuringAdaptation() {
        val modes = listOf(mode, mode.copy(width = 1920, height = 1080, level = 123),
            VideoMode("avc", 1920, 1080, 60, 500_000, 16_000_000, level = 42))
        val caps = MediaCapabilities(modes, false)
        val ladder = VideoTiers.ladder(caps, caps, 3840, 2160, VideoPreference.DETAIL)
        assertEquals(3840, ladder.first().encoder.width)
        assertTrue(ladder.all { it.encoder.mime == "video/hevc" })
        assertEquals(10_000_000, VideoTiers.qualityFloor(ladder.first()))
        assertTrue(VideoTiers.ladder(caps, caps, 1920, 1080, VideoPreference.DETAIL).all { it.encoder.width <= 1920 })
    }
    @Test fun aggregateIrapKeepsRecoveryDeadlineAndLeadingPicturesAreDiscarded() {
        val frames = mutableListOf<VideoAccessUnit>()
        var losses = 0
        val receiver = VideoReassembler(7, { losses++ }, frames::add).apply {
            mime = "video/hevc"; adaptiveTransport = true; recoveryEnabled = true
        }
        // RFC 7798 AP: one VPS and one IDR. No DONL is negotiated.
        val aggregate = byteArrayOf(96, 1, 0, 3, 64, 1, 1, 0, 3, 38, 1, -128)
        val packet = VideoRtp(10, 100, 7, true, aggregate, 100).bytes()
        receiver.receive(packet, packet.size, 0); receiver.tick(25_000)
        assertEquals(1, frames.size); assertTrue(frames.single().keyFrame)
        assertTrue(requireNotNull(frames.single().admissionDeadlineUs) > 1_000_000)
        val leading = VideoRtp(11, 200, 7, true, byteArrayOf(16, 1, -128), 100).bytes()
        receiver.receive(leading, leading.size, 30_000)
        assertEquals(1, frames.size); assertEquals(0, losses)
        val malformed = VideoRtp(12, 300, 7, true, aggregate.copyOf(aggregate.size - 1), 100).bytes()
        receiver.receive(malformed, malformed.size, 40_000)
        assertEquals(1, frames.size); assertEquals(1, losses)
        receiver.close()
    }
}
