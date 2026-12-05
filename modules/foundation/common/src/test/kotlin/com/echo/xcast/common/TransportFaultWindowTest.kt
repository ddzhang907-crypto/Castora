package com.echo.xcast.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TransportFaultWindowTest {
    @Test fun healthySamplesAreSilentAndPersistentFaultsAreBounded() {
        val window = TransportFaultWindow(30)
        assertNull(window.sample(0, 0))
        assertEquals("first", window.sample(1, 1))
        for (t in 2L..30L) assertNull(window.sample(t, t))
        assertEquals("ongoing", window.sample(31, 31))
        assertNull(window.sample(60, 31))
        assertEquals("recovered", window.sample(61, 31))
        assertNull(window.sample(120, 31))
        assertEquals("first", window.sample(121, 32))
        window.reset()
        assertNull(window.sample(122, 0))
        assertEquals("first", window.sample(123, 1))
    }
}
