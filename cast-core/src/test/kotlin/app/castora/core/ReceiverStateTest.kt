package app.castora.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReceiverStateTest {
    @Test fun launchWithValidDeviceMetadataStillCannotReceive() {
        val state = ReceiverState.initial(" Google ", " Pixel Tablet ")
        assertEquals("Google Pixel Tablet", state.deviceName)
        assertEquals(Reception.Unavailable, state.reception)
    }

    @Test fun existingManufacturerPrefixIsNotRepeated() {
        assertEquals("ACME TV", ReceiverState.initial("Acme", "ACME TV").deviceName)
        assertEquals("Acme AcmeOne", ReceiverState.initial("Acme", "AcmeOne").deviceName)
    }

    @Test fun systemNameAndHardwareHaveSeparateMeanings() {
        val named = ReceiverState.initial("Acme", "Panel", "  West studio  ")
        assertEquals("West studio", named.deviceName)
        assertEquals("Acme Panel", named.deviceModel)
        assertEquals("Acme Panel", ReceiverState.initial("Acme", "Panel", " unknown ").deviceName)
        assertNull(ReceiverState.initial(null, null, "West studio").deviceModel)
    }

    @Test fun missingPlatformValuesDoNotLeakIntoTheDisplayName() {
        assertNull(ReceiverState.initial(" UNKNOWN ", " ").deviceName)
        assertEquals("Living Room TV", ReceiverState.initial(null, "Living Room TV").deviceName)
        assertEquals("Acme", ReceiverState.initial("Acme", "unknown").deviceName)
    }
}
