package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.miracast.platform.*
import com.echo.xcast.miracast.rtsp.*
import com.echo.xcast.miracast.transport.*
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class MiracastProtocolTest {
    @Test fun capabilityExperimentsKeepRequiredFormatsAndNeverInventUnknownVendorSupport() {
        val query = request("GET_PARAMETER", 1, listOf("wfd_video_formats", "wfd_audio_codecs",
            "wfd_client_rtp_ports", "wfd_content_protection", "microsoft_latency_management_capability",
            "microsoft_color_space_conversion", "microsoft_cursor", "microsoft_max_bitrate",
            "wfd_hwe_version", "intel_friendly_name").joinToString("\r\n"))
        fun caps(profile: WfdCapabilityProfile) = WfdNegotiation("192.168.49.2", 20000, 20001,
            capabilityProfile = profile).receive(query).filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        val standard = caps(WfdCapabilityProfile.STANDARD).body
        val smaller = caps(WfdCapabilityProfile.PREFER_720P).body
        assertEquals(standard.replace("wfd_video_formats: 40 ", "wfd_video_formats: 28 "), smaller)
        val explicit = caps(WfdCapabilityProfile.EXPLICIT_NONE)
        assertTrue(explicit.body.startsWith(standard))
        assertTrue(explicit.body.contains("microsoft_latency_management_capability: none\r\n"))
        assertTrue(explicit.body.contains("microsoft_color_space_conversion: none\r\n"))
        assertTrue(explicit.body.contains("microsoft_cursor: none\r\n"))
        for (unknown in listOf("microsoft_max_bitrate", "wfd_hwe_version", "intel_friendly_name"))
            assertFalse(explicit.body.contains(unknown))
        assertEquals(explicit.body, RtspFramer().feed(explicit.encode()).single().body)
        assertTrue(smaller.contains("LPCM 00000003"))
        assertTrue(smaller.contains("20000 0 mode=play"))
    }

    private fun request(method: String, sequence: Int, body: String = "") =
        RtspMessage("$method rtsp://localhost/wfd1.0 RTSP/1.0", mapOf("cseq" to "$sequence"), body)
    private fun response(sequence: Int, headers: Map<String, String> = emptyMap()) =
        RtspMessage("RTSP/1.0 200 OK", mapOf("cseq" to "$sequence") + headers)

    @Test fun fragmentedAndCoalescedRtspPreservesBodyAndCseq() {
        val first = request("SET_PARAMETER", 83, "name: 康佳\r\n")
        val second = request("GET_PARAMETER", 2)
        val bytes = first.encode() + second.encode()
        val framer = RtspFramer()
        val messages = bytes.flatMap { framer.feed(byteArrayOf(it)) }
        assertEquals(listOf(83, 2), messages.map { it.cseq })
        assertEquals(first.body, messages.first().body)
        assertEquals(2, RtspFramer().feed(bytes).size)
        assertTrue(String(first.encode()).contains("CSeq: 83\r\n"))
    }
    @Test fun conflictingLengthsAndUnboundedHeadersAreRejected() {
        assertThrows(IllegalArgumentException::class.java) {
            RtspFramer().feed("GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: 1\r\ncontent-length: 2\r\n\r\nx".toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) { RtspFramer().feed(ByteArray(17 * 1024) { 65 }) }
        assertThrows(IllegalArgumentException::class.java) {
            RtspFramer().feed("GET_PARAMETER * RTSP/1.0\r\nCSeq: 1\r\nContent-Length: -1\r\n\r\n".toByteArray())
        }
    }
    @Test fun fullHandshakeReservesMediaBeforePlayAndMatchesResponsesByCseq() {
        val state = WfdNegotiation("192.168.49.2", 20000, 20001)
        val options = state.receive(request("OPTIONS", 90)).filterIsInstance<WfdNegotiation.Effect.Send>()
        assertEquals(90, options.first().message.cseq)
        state.receive(response(options.last().message.cseq))
        val caps = state.receive(request("GET_PARAMETER", 91, "wfd_video_formats\r\nwfd_content_protection\r\nwfd_client_rtp_ports\r\n"))
            .filterIsInstance<WfdNegotiation.Effect.Send>().single().message.body
        assertTrue(caps.contains("000001e1")); assertTrue(caps.contains("protection: none")); assertTrue(caps.contains("20000 0 mode=play"))
        state.receive(request("SET_PARAMETER", 92, "wfd_presentation_URL: rtsp://192.168.49.2/wfd1.0/streamid=0 none\r\n"))
        val setup = state.receive(request("SET_PARAMETER", 93, "wfd_trigger_method: SETUP\r\n"))
            .filterIsInstance<WfdNegotiation.Effect.Send>().last().message
        val effects = state.receive(response(setup.cseq, mapOf("session" to "abc;timeout=30", "transport" to "RTP/AVP/UDP;unicast;server_port=30000-30001")))
        assertTrue(effects.contains(WfdNegotiation.Effect.ReserveMedia))
        assertFalse(effects.any { it is WfdNegotiation.Effect.Send })
        val play = state.mediaReserved().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals("abc", play.header("session"))
        assertEquals(listOf(WfdNegotiation.Effect.Playing), state.receive(response(play.cseq)))
        assertEquals(WfdNegotiation.Phase.PLAYING, state.phase)
        val heartbeat = state.receive(request("GET_PARAMETER", 1)).filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals(1, heartbeat.cseq) // source CSeq is independent of our requests
        val tear = state.teardown().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals(listOf(WfdNegotiation.Effect.Closed), state.receive(response(tear.cseq)))
    }
    @Test fun foreignUrlAndUnrequestedResponseCannotAdvanceNegotiation() {
        assertThrows(IllegalArgumentException::class.java) { WfdNegotiation("192.168.49.2", 2, 3).receive(request("SET_PARAMETER", 1,
            "wfd_presentation_URL: rtsp://192.168.1.4/video none\r\n")) }
        assertThrows(IllegalStateException::class.java) { WfdNegotiation("192.168.49.2", 2, 3).receive(response(300)) }
    }
    private fun setupState(diagnostic: (String) -> Unit = {}, rtpPort: Int = 20000): Pair<WfdNegotiation, Int> {
        val state = WfdNegotiation("192.168.49.2", rtpPort, rtpPort + 1, diagnostic)
        state.receive(request("SET_PARAMETER", 1, "wfd_presentation_URL: rtsp://192.168.49.2/wfd1.0 none\r\n"))
        val setup = state.receive(request("SET_PARAMETER", 2, "wfd_trigger_method: SETUP\r\n"))
            .filterIsInstance<WfdNegotiation.Effect.Send>().last().message
        return state to setup.cseq
    }
    @Test fun latePlayReplyCannotReopenALocallyClosingSession() {
        for (status in listOf(200, 455)) {
            val (state, sequence) = setupState()
            state.receive(response(sequence, mapOf("session" to "desktop",
                "transport" to "RTP/AVP/UDP;unicast;server_port=30000-30001")))
            val play = state.mediaReserved().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            val teardown = state.teardown().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            assertTrue(state.receive(RtspMessage.response(play, status)).isEmpty())
            assertEquals(WfdNegotiation.Phase.CLOSING, state.phase)
            assertTrue(state.teardown().isEmpty())
            assertEquals(listOf(WfdNegotiation.Effect.Closed), state.receive(response(teardown.cseq)))
        }
    }

    @Test fun udpTransportVariantsReachPlayWithoutConfusingRtcpWithTcp() {
        // Synthetic interoperability fixtures; the first failed Windows capture did not log its header.
        for (transport in listOf(
            "RTP/AVP/UDP;unicast;server_port=30000-30001;rtcp=enabled",
            "rtp/avp/udp;Unicast;SERVER_PORT = 30000 - 30001;mode=\"PLAY\"",
            "RTP/AVP;unicast;server_port=\"30000-30001\"",
            "RTP/AVP/UDP;unicast;x-vendor=\"TCP;multicast,rtcp\";server_port=30000-30001",
        )) {
            val (state, sequence) = setupState()
            val wire = "RTSP/1.0 200 OK\r\nCSeq: $sequence\r\nSession: desktop\r\nTransport: $transport\r\n\r\n"
            val effects = state.receive(RtspFramer().feed(wire.toByteArray()).single())
            assertTrue(transport, effects.contains(WfdNegotiation.Effect.Transport(30000, 30001)))
            assertTrue(effects.contains(WfdNegotiation.Effect.ReserveMedia))
            val play = state.mediaReserved().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            assertEquals("desktop", play.header("session"))
            assertEquals(listOf(WfdNegotiation.Effect.Playing), state.receive(response(play.cseq)))
        }
    }
    @Test fun omittedAndZeroServerPortsRemainAvailableForPacketLearning() {
        for ((ports, expected) in listOf(
            "" to WfdNegotiation.Effect.Transport(null, null),
            ";server_port=0-0" to WfdNegotiation.Effect.Transport(null, null),
            ";server_port=30000" to WfdNegotiation.Effect.Transport(30000, null),
            ";server_port=30000-0" to WfdNegotiation.Effect.Transport(30000, null),
        )) {
            val (state, sequence) = setupState()
            val effects = state.receive(response(sequence, mapOf("session" to "desktop",
                "transport" to "RTP/AVP/UDP;unicast$ports")))
            assertTrue(effects.contains(expected))
        }
    }
    @Test fun capturedWindowsFeedbackSsrcIsNotATcpTransportOrAnRtcpPort() {
        // Captured on the V810 at 2026-10-19 17:32:36 after installing the parser fix.
        val (state, sequence) = setupState(rtpPort = 53748)
        val transport = "RTP/AVP/UDP;unicast;client_port=53748-53749;server_port=59328;ssrc=57fb25d6;rtcp-fb-ssrc=57fb25d7"
        val effects = state.receive(response(sequence, mapOf("session" to "desktop", "transport" to transport)))
        assertTrue(effects.contains(WfdNegotiation.Effect.Transport(59328, null)))
        assertTrue(effects.contains(WfdNegotiation.Effect.ReserveMedia))
        val play = state.mediaReserved().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals(listOf(WfdNegotiation.Effect.Playing), state.receive(response(play.cseq)))
    }
    @Test fun unsupportedOrMalformedTransportsFailBeforeMediaReservationWithReason() {
        for (transport in listOf(
            "RTP/AVP/TCP;unicast;interleaved=0-1",
            "RTP/AVP/UDP;MULTICAST;server_port=30000-30001",
            "RTP/AVP/UDP;unicast;interleaved=0-1",
            "RTP/AVPF/UDP;unicast", "RTP/AVP/UDP;unicast,RTP/AVP/TCP;unicast",
            "RTP/AVP/UDP;unicast;server_port=abc", "RTP/AVP/UDP;unicast;server_port=65536-0",
            "RTP/AVP/UDP;unicast;server_port=30000-30001garbage",
            "RTP/AVP/UDP;unicast;server_port=30000-0;SERVER_PORT=30002-0",
            "RTP/AVP/UDP;unicast;mode=\"PLAY",
        )) {
            val (state, sequence) = setupState()
            val failure = assertThrows(IllegalArgumentException::class.java) {
                state.receive(response(sequence, mapOf("session" to "desktop", "transport" to transport)))
            }
            assertTrue(transport, failure.message.orEmpty().contains("SETUP"))
            assertEquals(WfdNegotiation.Phase.SETUP, state.phase)
        }
    }
    @Test fun setupDiagnosticPreservesRejectedTransportAndDoesNotRepeatOnHeartbeats() {
        val messages = mutableListOf<String>()
        val (state, sequence) = setupState(messages::add)
        val transport = "RTP/AVP/TCP;unicast;interleaved=0-1"
        assertThrows(IllegalArgumentException::class.java) {
            state.receive(response(sequence, mapOf("session" to "desktop", "transport" to transport)))
        }
        repeat(3) { state.receive(request("GET_PARAMETER", 30 + it)) }
        assertEquals(listOf("SETUP transport=$transport"), messages)
    }
    @Test fun omittedCapabilityDiagnosticIsBoundedAndOnlyRecordedOnce() {
        val messages = mutableListOf<String>()
        val state = WfdNegotiation("192.168.49.2", 20000, 20001, messages::add)
        val names = "wfd_client_rtp_ports\r\nwfd_content_protection\r\n" +
            (1..100).joinToString("") { "vendor_parameter_$it\r\n" }
        repeat(3) { state.receive(request("GET_PARAMETER", it, names)) }
        assertEquals(1, messages.size)
        assertTrue(messages.single().contains("omitted=vendor_parameter_1,vendor_parameter_2"))
        assertFalse(messages.single().contains("wfd_client_rtp_ports"))
        assertTrue(messages.single().length <= "WFD capabilities omitted=".length + 1024)
        assertFalse(messages.single().contains('\n'))
    }
    @Test fun huaweiQueryDoesNotTurnUnknownVendorValuesIntoNone() {
        // Keys reconstructed from the failed V810 capability-response log at 2026-10-19 17:42:42.
        // The old capture contained no original request bytes; this is not a claimed wire capture.
        val names = listOf("wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports", "wfd_uibc_capability",
            "wfd_hwe_version", "wfd_hwe_vendor_id", "wfd_hwe_product_id", "wfd_hwe_hevc_formats",
            "wfd_hwe_vtp", "wfd_hwe_video_60fps", "wfd_hwe_avsync_sink")
        val state = WfdNegotiation("192.168.49.194", 34034, 34035)
        val query = request("GET_PARAMETER", 2, names.joinToString("\r\n", postfix = "\r\n"))
        val response = state.receive(RtspFramer().feed(query.encode()).single())
            .filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals(listOf("wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports", "wfd_uibc_capability"),
            response.body.lineSequence().filter(String::isNotEmpty).map { it.substringBefore(':') }.toList())
        assertTrue(response.body.contains("wfd_uibc_capability: none\r\n"))
        assertFalse(response.body.contains("wfd_hwe_"))
        val wire = response.encode().toString(Charsets.UTF_8)
        assertTrue(wire.startsWith("RTSP/1.0 200 OK\r\nCSeq: 2\r\nContent-Type: text/parameters\r\n"))
        assertTrue(wire.contains("Content-Length: ${response.body.toByteArray(Charsets.UTF_8).size}\r\n\r\n"))
        assertEquals(response.body, RtspFramer().feed(response.encode()).single().body)
    }
    @Test fun capabilityKeysHandleWhitespaceLfDuplicatesAndUnknownOnlyQueries() {
        val state = WfdNegotiation("192.168.49.2", 20000, 20001)
        val reply = state.receive(request("GET_PARAMETER", 1,
            "  wfd_audio_codecs \n wfd_audio_codecs:\t\r\nwfd_content_protection\r\nwfd_hwe_version\n"))
            .filterIsInstance<WfdNegotiation.Effect.Send>().single().message
        assertEquals("wfd_audio_codecs: AAC 00000001 00, LPCM 00000003 00\r\nwfd_content_protection: none\r\n", reply.body)
        for (body in listOf("", "wfd_hwe_version\r\n")) {
            val empty = state.receive(request("GET_PARAMETER", 2, body))
                .filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            val decoded = RtspFramer().feed(empty.encode()).single()
            assertEquals("0", decoded.header("content-length"))
            assertEquals("text/parameters", decoded.header("content-type"))
            assertEquals("", decoded.body)
        }
    }
    @Test fun capturedHuaweiM3PassesStagefrightPortGateAndSetupStillAdvertisesRtcp() {
        // Exact request captured at 2026-10-19 17:53:16, unlike the earlier reconstructed keys.
        val captured = "GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
            "Date: Mon, 19 Oct 2026 09:53:16 +0000\r\nServer: stagefright/1.2 (Linux;Android 10)\r\n" +
            "CSeq: 2\r\nContent-Type: text/parameters\r\nContent-Length: 213\r\n\r\n" +
            "wfd_video_formats\r\nwfd_audio_codecs\r\nwfd_client_rtp_ports\r\nwfd_uibc_capability\r\n" +
            "wfd_hwe_version\r\nwfd_hwe_vendor_id\r\nwfd_hwe_product_id\r\nwfd_hwe_hevc_formats\r\n" +
            "wfd_hwe_vtp\r\nwfd_hwe_video_60fps\r\nwfd_hwe_avsync_sink\r\n"
        // Independent interoperability gate from AOSP WifiDisplaySource::onReceiveM3Response:
        // frameworks/av @ 105928c9d30ed4c697cc4cdd9e68d8d47a695133, port0 valid && port1 == 0.
        fun stagefrightAccepts(value: String): Boolean {
            val ports = Regex("RTP/AVP/UDP;unicast ([0-9]+) ([0-9]+) mode=play").matchEntire(value) ?: return false
            return ports.groupValues[1].toInt() in 1..65535 && ports.groupValues[2].toInt() == 0
        }
        assertFalse(stagefrightAccepts("RTP/AVP/UDP;unicast 44086 44087 mode=play")) // Failed wire capture.
        for (rtpPort in listOf(20000, 44086)) {
            val state = WfdNegotiation("192.168.49.194", rtpPort, rtpPort + 1)
            val query = RtspFramer().feed(captured.toByteArray(Charsets.US_ASCII)).single()
            val reply = state.receive(query).filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            val decoded = RtspFramer().feed(reply.encode()).single()
            val ports = decoded.body.lineSequence().first { it.startsWith("wfd_client_rtp_ports:") }.substringAfter(": ")
            assertTrue(stagefrightAccepts(ports))
            assertEquals("RTP/AVP/UDP;unicast $rtpPort 0 mode=play", ports)
            assertEquals(decoded.body.toByteArray(Charsets.UTF_8).size, decoded.header("content-length")?.toInt())
            state.receive(request("SET_PARAMETER", 3, "wfd_presentation_URL: rtsp://192.168.49.194/wfd1.0/streamid=0 none\r\n"))
            val setup = state.receive(request("SET_PARAMETER", 4, "wfd_trigger_method: SETUP\r\n"))
                .filterIsInstance<WfdNegotiation.Effect.Send>().last().message
            assertEquals("RTP/AVP/UDP;unicast;client_port=$rtpPort-${rtpPort + 1}", setup.header("transport"))
            val effects = state.receive(response(setup.cseq, mapOf("session" to "huawei", "transport" to
                "RTP/AVP/UDP;unicast;server_port=30000-30001")))
            assertTrue(effects.contains(WfdNegotiation.Effect.Transport(30000, 30001)))
            val play = state.mediaReserved().filterIsInstance<WfdNegotiation.Effect.Send>().single().message
            assertEquals(listOf(WfdNegotiation.Effect.Playing), state.receive(response(play.cseq)))
        }
    }
    @Test fun rtpHandlesExtensionPaddingAndRejectsTruncation() {
        val bytes = ByteBuffer.allocate(12 + 8 + 188 + 4).put(0xb0.toByte()).put(33).putShort(65535.toShort())
            .putInt(123).putInt(456).putShort(0).putShort(1).putInt(0).put(0x47).put(ByteArray(187)).putInt(4).array()
        val packet = requireNotNull(RtpPacket.parse(bytes, bytes.size))
        assertEquals(65535, packet.sequence); assertEquals(188, packet.payload.size)
        assertNull(RtpPacket.parse(bytes, 14))
        bytes[20] = 0
        assertNull(RtpPacket.parse(bytes, bytes.size))
    }
    @Test fun reorderHandlesWrapDuplicatesAndLossWithinTenMilliseconds() {
        val delivered = mutableListOf<Int>(); var losses = 0
        val queue = RtpReorder({ packet, _ -> delivered += packet.sequence }, { losses++ })
        fun packet(sequence: Int) = RtpPacket(sequence, 0, 1, byteArrayOf(1))
        queue.accept(packet(65535), 1); queue.accept(packet(1), 2); queue.accept(packet(0), 3)
        queue.accept(packet(0), 4)
        assertEquals(listOf(65535, 0, 1), delivered)
        queue.accept(packet(3), 5); queue.drain(10006)
        assertEquals(listOf(65535, 0, 1, 3), delivered); assertEquals(1, losses)
    }
    @Test fun neighborParsingRequiresExactInterface() {
        val table = "192.168.49.3 dev p2p0 lladdr aa:bb:cc:dd:ee:02 REACHABLE\n192.168.49.2 dev p2p0 lladdr aa:bb:cc:dd:ee:01 STALE"
        assertEquals(2, NeighborTable.parse(table, "p2p0").size)
        assertTrue(NeighborTable.parse(table, "wlan0").isEmpty())
    }
    @Test fun containerOverflowChangesEpochAndCloseWakesReader() {
        var now = 1L
        val registry = ContainerRegistry { now }
        val producer = registry.create {}
        val lease = registry.open(producer.id)
        assertThrows(IllegalStateException::class.java) { registry.open(producer.id) }
        val buffer = ByteBuffer.allocateDirect(65535)
        producer.offer(byteArrayOf(1), now)
        val first = lease.read(buffer) as ContainerReadResult.Data
        lease.onVideoFrameDecoded()
        producer.offer(byteArrayOf(2), now); now = 1_500_002
        producer.offer(byteArrayOf(3), now)
        val next = lease.read(buffer) as ContainerReadResult.Data
        assertTrue(next.epoch > first.epoch); assertEquals(3, buffer.get().toInt())
        val worker = Executors.newSingleThreadExecutor()
        try {
            val waiting = worker.submit<ContainerReadResult> { lease.read(buffer, 1000) }
            producer.close()
            assertEquals(ContainerReadResult.Closed, waiting.get(750, TimeUnit.MILLISECONDS))
            assertThrows(IllegalStateException::class.java) { registry.open(producer.id) }
        } finally { worker.shutdownNow(); lease.close() }
    }
}
