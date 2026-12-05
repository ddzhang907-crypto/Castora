package com.echo.xcast.input

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class InputMessageQueueTest {
    private fun event(action: String, revision: Int = 1) = buildJsonObject {
        put("lease", "a"); put("geometry", revision)
        put("event", buildJsonObject { put("kind", "touch"); put("action", action) })
    }
    @Test fun movementCoalescesWithoutDroppingGestureBoundaries() {
        val queue = InputMessageQueue(3)
        assertTrue(queue.offer("EVENT", event("down")))
        repeat(100) { assertTrue(queue.offer("EVENT", event("move"))) }
        assertTrue(queue.offer("EVENT", event("up")))
        assertEquals(listOf("down", "move", "up"), List(3) { queue.poll()!!.second["event"]!!.jsonObject["action"]!!.jsonPrimitive.content })
        assertNull(queue.poll())
    }
    @Test fun boundariesAndGeometryChangesCannotBeCoalescedOnOverflow() {
        val queue = InputMessageQueue(2)
        assertTrue(queue.offer("EVENT", event("move", 1)))
        assertTrue(queue.offer("EVENT", event("move", 2)))
        assertFalse(queue.offer("EVENT", event("up", 2)))
        queue.clear()
        assertNull(queue.poll())
    }
}
