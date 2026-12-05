package com.echo.xcast.sender.input

import org.junit.Assert.*
import org.junit.Test

class SystemInputAccessTest {
    @Test fun missingPermissionNeverInitializesBackend() {
        assertNull(systemInputOrNull(false) { error("Must not construct an input backend") })
    }
    @Test fun grantedPermissionUsesOnlySystemBackend() {
        val backend = Any()
        assertSame(backend, systemInputOrNull(true) { backend })
    }
    @Test fun unavailablePlatformApiDisablesInput() {
        assertNull(systemInputOrNull<Any>(true) { throw NoSuchMethodException() })
        assertNull(systemInputOrNull<Any>(true) { throw SecurityException() })
    }
}
