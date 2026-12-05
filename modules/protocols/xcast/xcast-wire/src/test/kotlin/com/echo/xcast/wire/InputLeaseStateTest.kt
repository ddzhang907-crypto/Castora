package com.echo.xcast.wire

import org.junit.Assert.*
import org.junit.Test

class InputLeaseStateTest {
    private val state = InputLeaseState(InputCapabilities("touch", 10, false, false, setOf("back", "home", "recents")))
    private val down = InputEvent("touch", "down", listOf(InputPoint(7, .2f, .8f)), 7)
    @Test fun cannotInjectBeforeGrantOrAfterRelease() {
        assertThrows(IllegalArgumentException::class.java) { state.accept("a", 1, down) }
        state.grant("a", 1); state.accept("a", 1, down); state.release()
        assertThrows(IllegalArgumentException::class.java) { state.accept("a", 1, down) }
    }
    @Test fun changingGeometryOrOwnerRejectsOldEventsAndClearsContacts() {
        state.grant("a", 1); state.accept("a", 1, down)
        state.grant("b", 2)
        assertThrows(IllegalArgumentException::class.java) { state.accept("a", 2, down) }
        assertThrows(IllegalArgumentException::class.java) { state.accept("b", 1, down) }
        state.accept("b", 2, down)
    }
    @Test fun explicitNavigationIsAllowedWithinCurrentLease() {
        state.grant("a", 1)
        for (action in listOf("back", "home", "recents")) state.accept("a", 1, InputEvent("action", action))
    }
}
