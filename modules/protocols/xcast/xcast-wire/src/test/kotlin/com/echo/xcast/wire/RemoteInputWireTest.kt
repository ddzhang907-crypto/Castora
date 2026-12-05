package com.echo.xcast.wire

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class RemoteInputWireTest {
    private val caps = InputCapabilities("touch", 10, false, false, setOf("back"))
    private val a = InputPoint(3, .25f, .75f)
    private val b = InputPoint(8, .5f, .5f)
    @Test fun twoContactsKeepIdentityWhenFirstIsLifted() {
        val sequence = InputSequence(caps)
        sequence.accept(InputEvent("touch", "down", listOf(a), 3))
        sequence.accept(InputEvent("touch", "down", listOf(a, b), 8))
        sequence.accept(InputEvent("touch", "up", listOf(a, b), 3))
        sequence.accept(InputEvent("touch", "move", listOf(b)))
        sequence.accept(InputEvent("touch", "up", listOf(b), 8))
    }
    @Test fun unknownContactsAndDuplicateDownAreRejected() {
        val sequence = InputSequence(caps)
        assertThrows(IllegalArgumentException::class.java) { sequence.accept(InputEvent("touch", "move", listOf(a))) }
        sequence.accept(InputEvent("touch", "down", listOf(a), 3))
        assertThrows(IllegalArgumentException::class.java) { sequence.accept(InputEvent("touch", "down", listOf(a), 3)) }
        sequence.reset()
        sequence.accept(InputEvent("touch", "down", listOf(a), 3))
    }
    @Test fun malformedCoordinatesAndUnsupportedGesturesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { InputPoint(0, Float.NaN, 0f) }
        assertThrows(IllegalArgumentException::class.java) { InputPoint(0, 1.01f, 0f) }
        assertThrows(IllegalArgumentException::class.java) { InputCapabilities("gesture", 1, false, false) }
        for (kind in listOf("key", "mouse", "scroll")) {
            assertThrows(IllegalArgumentException::class.java) { InputEvent(kind) }
        }
    }
    @Test fun fixedWireVectorAndDisplayEdgesAreStable() {
        val vector = """{"kind":"touch","action":"down","points":[{"id":3,"x":0.25,"y":0.75}],"changedId":3}"""
        val event = InputEvent.parse(Json.parseToJsonElement(vector).jsonObject)
        assertEquals(InputEvent("touch", "down", listOf(a), 3), event)
        assertEquals(Json.parseToJsonElement(vector), event.json())
        val geometry = InputGeometry(1, 1920, 1080, 1920, 1080)
        assertEquals(1919f to 1079f, geometry.map(InputPoint(0, 1f, 1f)))
        assertEquals(geometry, InputGeometry.parse(geometry.json()))
    }
}
