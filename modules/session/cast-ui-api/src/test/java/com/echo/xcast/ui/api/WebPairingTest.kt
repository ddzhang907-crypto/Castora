package com.echo.xcast.ui.api

import org.junit.Assert.*
import org.junit.Test

class WebPairingTest {
    @Test fun onlyValidUnexpiredCodesAreDisplayed() {
        val pairing = WebPairing("https://cast.example.test", "12345678", 2000)
        assertEquals("1234 5678", pairing.visibleCode(1999))
        assertNull(pairing.visibleCode(2000))
        assertNull(pairing.copy(code = null).visibleCode(1000))
        assertNull(pairing.copy(code = "1234abcd").visibleCode(1000))
        assertNull(pairing.copy(expiresAt = null).visibleCode(1000))
    }
}
