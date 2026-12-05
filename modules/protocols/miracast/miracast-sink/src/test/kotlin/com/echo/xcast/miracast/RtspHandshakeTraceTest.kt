package com.echo.xcast.miracast

import com.echo.xcast.miracast.rtsp.*
import org.junit.Assert.*
import org.junit.Test

class RtspHandshakeTraceTest {
    private val negotiating = WfdNegotiation.Phase.NEGOTIATING
    private fun request(method: String, seq: Int = 1, body: String = "") =
        RtspMessage("$method * RTSP/1.0", mapOf("cseq" to "$seq"), body)

    @Test fun separateCseqDirectionsMeasureLocalPeerAndCapabilityWaits() {
        val logs = mutableListOf<String>()
        val trace = RtspHandshakeTrace(100, 105, logs::add)
        val incoming = request("OPTIONS")
        val outgoing = request("OPTIONS")
        trace.received(incoming, 110, negotiating)
        trace.sent(outgoing, 118, 120, negotiating)
        val response = RtspMessage.response(outgoing)
        trace.received(response, 140, negotiating)
        trace.sent(response, 149, 150, negotiating)
        val query = request("GET_PARAMETER", 2, "wfd_audio_codecs\r\n")
        trace.received(query, 160, negotiating)
        val capabilities = RtspMessage.response(query, body = "wfd_audio_codecs: AAC 00000001 00\r\n")
        trace.sent(capabilities, 168, 170, negotiating)
        val selection = request("SET_PARAMETER", 3, "wfd_audio_codecs: AAC 00000001 00\r\n")
        trace.received(selection, 9170, negotiating)
        assertTrue(logs.any { it.contains("tMs=40") && it.contains("match=OPTIONS peerResponseMs=20") })
        assertTrue(logs.any { it.contains("tMs=50") && it.contains("writeMs=1 match=OPTIONS localResponseMs=40") })
        assertTrue(logs.any { it.contains("match=GET_PARAMETER localResponseMs=10") })
        assertTrue(logs.any { it.contains("sinceTxMs=9000") && it.contains("sinceCapabilitiesMs=9000") })
    }

    @Test fun optionalTimingRemainsBoundedAndDoesNotDuplicateWireMessages() {
        val logs = mutableListOf<String>()
        val trace = RtspHandshakeTrace(0, 1, logs::add)
        val message = request("GET_PARAMETER")
        repeat(100) { trace.received(message, it.toLong(), negotiating) }
        assertEquals(48, logs.count { it.contains(" event=") })
        assertEquals(1, logs.count { it.contains("suppressed=true") })
        assertFalse(logs.any { "RTSP wire" in it })
        val count = logs.size
        for (phase in listOf(WfdNegotiation.Phase.PLAYING, WfdNegotiation.Phase.CLOSING, WfdNegotiation.Phase.CLOSED)) {
            trace.received(message, 100, phase)
            trace.sent(RtspMessage.response(message), 100, 101, phase)
        }
        assertEquals(count, logs.size)
    }
}
