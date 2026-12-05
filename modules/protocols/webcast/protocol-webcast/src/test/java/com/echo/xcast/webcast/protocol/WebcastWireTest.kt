package com.echo.xcast.webcast.protocol

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.*

class WebcastWireTest {
    @Test fun matchesSharedReceiverGoldenFixtures() {
        for ((name, valid) in listOf("receiver-valid.json" to true, "receiver-invalid.json" to false)) {
            val raw = java.io.File(System.getProperty("webcast.contracts"), name).readText()
            for (frame in Json.parseToJsonElement(raw).jsonArray) assertEquals(frame.toString(), valid, WebcastWire.parse(frame.toString()) != null)
        }
    }
    @Test fun rejectsIdentityCoercionUnknownFieldsAndLargeCandidates() {
        val frame = """{"version":1,"type":"paired","requestId":"r","sessionId":"s","generation":1,"token":"t"}"""
        assertNotNull(WebcastWire.parse(frame))
        assertNull(WebcastWire.parse(frame.replace("\"generation\":1", "\"generation\":\"1\"")))
        assertNull(WebcastWire.parse(frame.replace("\"version\":1", "\"version\":2")))
        assertNull(WebcastWire.parse(frame.dropLast(1) + ",\"receiverToken\":\"other\"}"))
        assertNull(WebcastWire.parse("""{"version":1,"type":"ice","requestId":"r","sessionId":"s","generation":1,"token":"t","candidate":"${"x".repeat(2049)}","sdpMid":"0","sdpMLineIndex":0}"""))
    }
    @Test fun acceptsNullCandidateAndBusyRegistration() {
        assertNotNull(WebcastWire.parse("""{"version":1,"type":"ice","requestId":"r","sessionId":"s","generation":1,"token":"t","candidate":null,"sdpMid":null,"sdpMLineIndex":null}"""))
        assertNotNull(WebcastWire.parse("""{"version":1,"type":"registered","requestId":"r","receiverId":"tv","token":"t","code":null,"expiresAt":null}"""))
    }
}
