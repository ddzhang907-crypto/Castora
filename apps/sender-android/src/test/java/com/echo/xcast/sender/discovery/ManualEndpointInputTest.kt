package com.echo.xcast.sender.discovery

import org.junit.Assert.*
import org.junit.Test

class ManualEndpointInputTest {
    @Test fun chineseKeyboardPunctuationPreservesStrictIpv4Destination() {
        assertEquals(ManualEndpoint("192.168.1.104", 41080), ManualEndpoint.parse("192。168．1。104：41080"))
        for (value in listOf("localhost：80", "127。0。0。1：80", "192。168。1。256：80", "192。168。1。104：0"))
            assertTrue(runCatching { ManualEndpoint.parse(value) }.isFailure)
    }
}
