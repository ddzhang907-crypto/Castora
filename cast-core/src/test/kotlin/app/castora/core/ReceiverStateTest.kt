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

    @Test fun missingPlatformValuesDoNotLeakIntoTheDisplayName() {
        assertNull(ReceiverState.initial(" UNKNOWN ", " ").deviceName)
        assertEquals("Living Room TV", ReceiverState.initial(null, "Living Room TV").deviceName)
        assertEquals("Acme", ReceiverState.initial("Acme", "unknown").deviceName)
    }
}
