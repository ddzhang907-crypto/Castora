package com.echo.xcast.miracast

import com.echo.xcast.api.ReceiverVideoQuality
import com.echo.xcast.miracast.rtsp.*
import org.junit.Assert.*
import org.junit.Test

class WfdVideoQualityTest {
    @Test fun allQualityAndSwitchCombinationsFilterExtendedModes() {
        for (quality in VideoQuality.entries) for (hevc in listOf(false, true)) for (uhd in listOf(false, true)) {
            val video = WfdVideoCapabilities(quality, { _, _, _ -> true }, hevc, uhd, { _, _, _, _, _ -> true })
            val maxWidth = when {
                quality == VideoQuality.SMOOTH -> 1280
                quality == VideoQuality.CLEAR && uhd -> 3840
                else -> 1920
            }
            assertEquals(maxWidth, video.extended.modes.maxOf { it.width })
            assertEquals(hevc, video.extended.modes.any { it.hevc })
            assertEquals(quality == VideoQuality.CLEAR && uhd, video.extended.modes.any { it.width == 2560 })
        }
    }
    @Test fun qhdSixtyRequiresThirtyAndM4SelectsVesaFromSnapshot() {
        val noThirty = WfdVideoCapabilities(VideoQuality.CLEAR, { _, _, _ -> true }, true, true,
            { _, _, _, _, fps -> fps == 60 })
        assertFalse(noThirty.extended.modes.any { it.width == 2560 })
        for (r2 in listOf(true, false)) {
            val video = WfdVideoCapabilities(VideoQuality.CLEAR, { _, _, _ -> true }, true, true,
                { _, _, w, _, _ -> w <= 2560 })
            val state = WfdNegotiation("192.168.49.2", 2, 3, video = video)
            val selected = com.echo.xcast.miracast.wire.ExtendedVideoFormats(listOf(
                com.echo.xcast.miracast.wire.WfdVideoMode("video/hevc", 1, 2560, 1440, 60)))
            val name = if (r2) "wfd2_video_formats" else "wfdx_video_formats"
            state.receive(message("GET_PARAMETER", "$name\r\n"))
            state.receive(message("SET_PARAMETER", "$name: ${selected.encode(r2)}\r\n"))
            assertEquals(2560 to 1440, state.videoDimensions)
            assertEquals("video/hevc", state.videoMime)
        }
    }
    @Test fun extendedM3AndM4UseTheSameSnapshotAndUnknownVendorsStayOmitted() {
        val video = WfdVideoCapabilities(VideoQuality.CLEAR, { _, _, _ -> true }, true, true,
            { _, _, _, _, fps -> fps == 30 })
        val state = WfdNegotiation("192.168.49.2", 2, 3, video = video)
        val m3 = (state.receive(message("GET_PARAMETER", "wfd_video_formats\r\nwfd2_video_formats\r\nwfdx_video_formats\r\nwfd_hwe_hevc_formats\r\n"))
            .single() as WfdNegotiation.Effect.Send).message.body
        assertFalse(m3.contains("wfd_video_formats:")); assertFalse(m3.contains("wfd_hwe_hevc_formats"))
        assertTrue(m3.contains("wfd2_video_formats:")); assertTrue(m3.contains("wfdx_video_formats:"))
        val selected = com.echo.xcast.miracast.wire.ExtendedVideoFormats(listOf(
            com.echo.xcast.miracast.wire.WfdVideoMode("video/hevc", 1, 3840, 2160, 30)))
        state.receive(message("SET_PARAMETER", "wfd2_video_formats: ${selected.encode(true)}\r\n"))
        assertEquals("video/hevc", state.videoMime); assertEquals(3840 to 2160, state.videoDimensions)
        val sixty = com.echo.xcast.miracast.wire.ExtendedVideoFormats(listOf(
            com.echo.xcast.miracast.wire.WfdVideoMode("video/hevc", 1, 3840, 2160, 60)))
        assertThrows(IllegalArgumentException::class.java) {
            state.receive(message("SET_PARAMETER", "wfd2_video_formats: ${sixty.encode(true)}\r\n"))
        }
    }
    private fun message(method: String, body: String) = RtspMessage("$method * RTSP/1.0", mapOf("cseq" to "1"), body)
    private fun selected(mask: String) = message("SET_PARAMETER",
        "wfd_video_formats: 00 00 01 10 $mask 00000000 00000000 00 0000 0000 00 none none\r\n")

    @Test fun clearAdvertisesAndAccepts1080p60WhileSmoothRejects1080p() {
        val clear = WfdNegotiation("192.168.49.2", 2, 3, video = WfdVideoCapabilities(com.echo.xcast.miracast.rtsp.VideoQuality.CLEAR))
        val smooth = WfdNegotiation("192.168.49.2", 2, 3, video = WfdVideoCapabilities(com.echo.xcast.miracast.rtsp.VideoQuality.SMOOTH))
        fun capabilities(state: WfdNegotiation) = (state.receive(message("GET_PARAMETER", "wfd_video_formats\r\n"))
            .single() as WfdNegotiation.Effect.Send).message.body
        assertTrue(capabilities(clear).contains("40 00 03 10 000001e1"))
        assertTrue(capabilities(smooth).contains("30 00 03 10 00000061"))
        clear.receive(selected("00000100"))
        smooth.receive(selected("00000040"))
        for (mask in listOf("00000080", "00000100", "00000200", "00000000"))
            assertThrows(IllegalArgumentException::class.java) { smooth.receive(selected(mask)) }
    }

    @Test fun unavailableHardwareModesAreNeverAdvertisedOrAccepted() {
        val video = WfdVideoCapabilities(com.echo.xcast.miracast.rtsp.VideoQuality.CLEAR) { _, height, fps -> height <= 720 && fps <= 30 }
        assertEquals(0x20L, video.ceaMask)
        assertEquals("28", video.native(false))
        val state = WfdNegotiation("192.168.49.2", 2, 3, video = video)
        state.receive(selected("00000020"))
        assertThrows(IllegalArgumentException::class.java) { state.receive(selected("00000040")) }
    }
}
