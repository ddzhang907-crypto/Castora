package com.echo.xcast.webcast.api

import org.junit.Assert.*
import org.junit.Test

class WebcastStreamsTest {
    @Test fun leaseIsExclusiveAndRetirementIsIdempotent() {
        val registry = WebcastStreams(1); var releases = 0
        assertFalse(registry.busy)
        val registration = registry.register(WebcastIdentity("one", 1), { true }) { releases++ }
        val lease = registry.acquire(registration.resource)!!
        assertNull(registry.acquire(registration.resource))
        registration.close()
        assertTrue(registry.busy)
        assertEquals(0, releases)
        assertFalse(lease.send(WebcastSignal.Status(true)))
        assertThrows(IllegalStateException::class.java) { registry.register(WebcastIdentity("two", 1), { true }) {} }
        lease.close(); lease.close(); registration.close()
        assertEquals(1, releases)
        assertFalse(registry.busy)
        assertNull(registry.acquire(registration.resource))
        registry.register(WebcastIdentity("two", 1), { true }) {}.close()
    }
    @Test fun unconsumedResourceReleasesImmediatelyAndQueueIsBounded() {
        val registry = WebcastStreams(); var releases = 0
        val registration = registry.register(WebcastIdentity("one", 1), { true }) { releases++ }
        repeat(130) { assertTrue(registration.offer(WebcastSignal.Ice("candidate", "0", 0))) }
        assertFalse(registration.offer(WebcastSignal.Offer("sdp")))
        registration.close(); registration.close()
        assertEquals(1, releases)
    }

    @Test fun independentPeersRetainCapacityUntilOnlyTheirNativeLeaseRetires() {
        val registry = WebcastStreams(2)
        val sent = mutableListOf<String>()
        var releases = 0
        val first = registry.register(WebcastIdentity("one", 1), { sent += "one"; true }) { releases++ }
        val second = registry.register(WebcastIdentity("two", 1), { sent += "two"; true }) { releases++ }
        val one = registry.acquire(first.resource)!!
        val two = registry.acquire(second.resource)!!
        first.close()
        assertTrue(registry.busy)
        assertThrows(IllegalStateException::class.java) { registry.register(WebcastIdentity("three", 1), { true }) {} }
        assertTrue(two.send(WebcastSignal.Status(true)))
        assertEquals(listOf("two"), sent)
        one.close()
        assertFalse(registry.busy)
        assertEquals(1, releases)
        registry.register(WebcastIdentity("three", 1), { true }) {}.close()
        assertTrue(two.send(WebcastSignal.Status(true)))
        two.close(); second.close()
        assertEquals(2, releases)
        assertEquals(0, registry.occupied)
    }
}
