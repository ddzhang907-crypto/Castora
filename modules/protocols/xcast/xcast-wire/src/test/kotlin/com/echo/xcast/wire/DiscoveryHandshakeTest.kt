package com.echo.xcast.wire

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DiscoveryHandshakeTest {
    @Test fun helloAndHeartbeatNeverAdvertiseMedia() {
        val peer = DiscoveryHandshake("tv", "Same name", "connection")
        val hello = XCastMessages.hello(1, "phone", "Phone")
        val caps = peer.receive(hello)
        assertEquals(setOf("discovery"), XCastMessages.receiver(caps, 1, "tv").features)
        assertEquals(JsonPrimitive(false), caps.body["videoMirror"])
        assertEquals(JsonPrimitive(false), caps.body["playbackAudio"])
        assertEquals(caps, peer.receive(hello))
        assertEquals("PONG", peer.receive(ControlMessage("PING", 2, "connection")).type)
        assertEquals("NOT_READY", peer.receive(ControlMessage("CONFIG", 3, "connection")).body.string("code"))
    }

    @Test fun checksVersionOrderSessionAndReusedRequestIds() {
        val peer = DiscoveryHandshake("tv", "TV", "connection")
        assertEquals("UNSUPPORTED_VERSION", peer.receive(ControlMessage("HELLO", 1, version = 2)).body.string("code"))
        assertFalse(peer.introduced)
        assertEquals("INVALID_STATE", peer.receive(ControlMessage("PING", 1)).body.string("code"))
        assertEquals("CAPS", peer.receive(XCastMessages.hello(2, "phone", "Phone")).type)
        assertEquals("INVALID_MESSAGE", peer.receive(ControlMessage("PING", 2, "connection")).body.string("code"))
        assertEquals("INVALID_STATE", peer.receive(ControlMessage("PING", 3, "old")).body.string("code"))
        assertEquals("PONG", peer.receive(ControlMessage("PING", 4, "connection")).type)
    }

    @Test fun validatesResolvedIdentityDuringHello() {
        val caps = DiscoveryHandshake("different-tv", "TV", "session").receive(XCastMessages.hello(1, "p", "P"))
        assertThrows(IllegalArgumentException::class.java) { XCastMessages.receiver(caps, 1, "selected-tv") }
        assertEquals("different-tv", XCastMessages.receiver(caps, 1).deviceId)
    }
}
