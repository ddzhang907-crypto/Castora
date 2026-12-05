package com.echo.xcast.miracast

import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.wire.ExtendedVideoFormats
import com.echo.xcast.miracast.wire.WfdVideoMode
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class WfdDisplayEdidTest {
    @Test fun r2UhdUsesTheUnchangedMixCastEdidForAvcAndHevcAtThirtyAndSixtyFps() {
        for (mime in listOf("video/avc", "video/hevc")) for (fps in listOf(30, 60)) {
            val video = WfdVideoCapabilities(VideoQuality.CLEAR, hevc = mime == "video/hevc", uhd = true,
                codecSupported = { codec, _, _, _, rate -> codec == mime && rate <= fps })
            val state = negotiation(video)
            val reply = query(state, "wfd_video_formats", "wfd2_video_formats", "wfd_display_edid")
            val params = parameters(reply)
            assertTrue(params.containsKey("wfd2_video_formats"))
            assertFalse(params.containsKey("wfd_video_formats"))
            val edid = params.getValue("wfd_display_edid").split(' ')
            assertEquals("0002", edid[0])
            assertEquals(512, edid[1].length)
            val bytes = edid[1].chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            // Fingerprint of the exact 256-byte value in the supplied WifiDisplaySink.java.
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            assertEquals("5290be1f2750050d23a6990b106fe61266ce3eea6343c5ec4345f59800757174", digest)
            for (block in bytes.toList().chunked(128)) assertEquals(0, block.sumOf { it.toInt() and 255 } % 256)

            // The larger M3 body must retain its full EDID and the correct byte length on the wire.
            val decoded = RtspFramer().feed(reply.encode()).single()
            assertEquals(reply.body, decoded.body)
            assertEquals(reply.body.toByteArray(Charsets.UTF_8).size.toString(), decoded.header("content-length"))

            val selection = ExtendedVideoFormats(listOf(WfdVideoMode(mime, 1, 3840, 2160, fps)))
            state.receive(RtspMessage("SET_PARAMETER * RTSP/1.0", mapOf("cseq" to "2"),
                "wfd2_video_formats: ${selection.encode(true)}\r\n"))
            assertEquals(3840 to 2160, state.videoDimensions)
            assertEquals(mime, state.videoMime)
        }
    }

    @Test fun disabledOrUnavailableUhdAndProtectedPlaybackKeepEdidNone() {
        val cases = listOf(
            WfdVideoCapabilities(VideoQuality.CLEAR),
            capabilities(uhd = false),
            capabilities(quality = VideoQuality.NORMAL),
            capabilities(quality = VideoQuality.SMOOTH),
            capabilities(maxWidth = 2560),
            capabilities(maxWidth = 1920),
            capabilities(maxWidth = 0),
        ).map(::negotiation) + negotiation(capabilities(), hdcpPort = 1024)
        for (state in cases) {
            val reply = query(state, "wfd_video_formats", "wfd2_video_formats", "wfd_display_edid")
            assertEquals("none", parameters(reply)["wfd_display_edid"])
        }
    }

    @Test fun edidCanBeQueriedSeparatelyAndDoesNotDependOnParameterOrder() {
        val state = negotiation(capabilities())
        val beforeVideo = query(state, "wfd_display_edid")
        val videoFirst = query(state, "wfd2_video_formats", "wfd_display_edid")
        val edidFirst = query(state, "wfd_display_edid", "wfd2_video_formats")
        val afterVideo = query(state, "wfd_display_edid")
        assertTrue(parameters(beforeVideo).getValue("wfd_display_edid").startsWith("0002 "))
        assertEquals(parameters(videoFirst), parameters(edidFirst))
        assertEquals(parameters(beforeVideo)["wfd_display_edid"], parameters(videoFirst)["wfd_display_edid"])
        assertEquals(beforeVideo.body, afterVideo.body)
    }

    @Test fun unrequestedEdidAndEmptyKeepalivesRemainUnchanged() {
        val state = negotiation(capabilities())
        assertEquals(setOf("wfd2_video_formats"), parameters(query(state, "wfd2_video_formats")).keys)
        assertEquals("", query(state).body)
        val repeated = query(state, "wfd_display_edid", "wfd_display_edid")
        assertEquals(1, repeated.body.lineSequence().count { it.startsWith("wfd_display_edid:") })
    }

    private fun capabilities(quality: VideoQuality = VideoQuality.CLEAR, uhd: Boolean = true,
        maxWidth: Int = 3840) = WfdVideoCapabilities(quality, hevc = true, uhd = uhd,
        codecSupported = { _, _, width, _, _ -> width <= maxWidth })

    private fun negotiation(video: WfdVideoCapabilities, hdcpPort: Int? = null) =
        WfdNegotiation("192.168.49.2", 19000, 19001, video = video, hdcpPort = hdcpPort)

    private fun query(state: WfdNegotiation, vararg names: String): RtspMessage {
        val request = RtspMessage("GET_PARAMETER * RTSP/1.0", mapOf("cseq" to "1"),
            names.joinToString("") { "$it\r\n" })
        return (state.receive(request).single() as WfdNegotiation.Effect.Send).message
    }

    private fun parameters(message: RtspMessage): Map<String, String> = message.body.lineSequence()
        .filter { it.isNotBlank() }.associate { it.substringBefore(':') to it.substringAfter(':').trim() }
}
