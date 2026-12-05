package com.echo.xcast.common.android

import org.junit.Assert.*
import org.junit.Test

class AudioDecoderPreferenceTest {
    @Test fun onlyKnownPlatformAacIsPreferredAndOtherOrderingIsStable() {
        val all = listOf("vendor-one", "OMX.google.aac.decoder", "vendor-two", "c2.android.aac.decoder")
        assertEquals(listOf("OMX.google.aac.decoder", "c2.android.aac.decoder", "vendor-one", "vendor-two"),
            AudioDecoderPreference.order("audio/mp4a-latm", all) { it })
        assertSame(all, AudioDecoderPreference.order("audio/mpeg", all) { it })
        assertSame(all, AudioDecoderPreference.order("video/avc", all) { it })
        val secure = listOf("vendor.secure")
        assertSame(secure, AudioDecoderPreference.order("audio/mp4a-latm", secure) { it })
    }
}
