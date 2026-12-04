package app.castora.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceIdentityTest {
    @Test fun normalizedModelAlsoProvidesTheFallbackName() {
        val device = DeviceIdentity.from(" Google ", " Pixel Tablet ")
        assertEquals("Google Pixel Tablet", device.deviceName)
        assertEquals(device.deviceModel, device.deviceName)
    }

    @Test fun existingManufacturerPrefixIsNotRepeated() {
        assertEquals("ACME TV", DeviceIdentity.from("Acme", "ACME TV").deviceName)
        assertEquals("Acme AcmeOne", DeviceIdentity.from("Acme", "AcmeOne").deviceName)
    }

    @Test fun systemNameAndHardwareHaveSeparateMeanings() {
        val named = DeviceIdentity.from("Acme", "Panel", "  West studio  ")
        assertEquals("West studio", named.deviceName)
        assertEquals("Acme Panel", named.deviceModel)
        assertEquals("Acme Panel", DeviceIdentity.from("Acme", "Panel", " unknown ").deviceName)
        assertNull(DeviceIdentity.from(null, null, "West studio").deviceModel)
    }

    @Test fun missingPlatformValuesDoNotLeakIntoTheDisplayName() {
        assertNull(DeviceIdentity.from(" UNKNOWN ", " ").deviceName)
        assertEquals("Living Room TV", DeviceIdentity.from(null, "Living Room TV").deviceName)
        assertEquals("Acme", DeviceIdentity.from("Acme", "unknown").deviceName)
    }
}
