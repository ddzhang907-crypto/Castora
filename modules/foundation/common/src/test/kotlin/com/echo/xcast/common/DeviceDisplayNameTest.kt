package com.echo.xcast.common

import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceDisplayNameTest {
    @Test fun replacesVendorInDeviceNamesRegardlessOfCase() {
        for (vendor in listOf("konka", "KONKA", "Konka", "KoNkA")) {
            assertEquals("echo Android TV V810", displayDeviceModel("$vendor Android TV V810"))
        }
    }

    @Test fun replacesEveryOccurrenceWithoutChangingTheModel() {
        assertEquals("echo TV echo-V810", displayDeviceModel("KONKA TV Konka-V810"))
    }

    @Test fun preservesOtherModelsAndEmptyNames() {
        for (model in listOf("vivo V2172A", "echo Android TV V810", "客厅电视", "")) {
            assertEquals(model, displayDeviceModel(model))
        }
    }
}
