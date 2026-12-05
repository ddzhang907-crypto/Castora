package com.echo.xcast.common.android

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale

class LegacyVideoDecoderPolicyTest {
    @Test fun vendorVideoCandidatesDoNotRequireAModelOrVendorAllowlist() {
        for (codec in listOf(
            "OMX.hisi.video.decoder.avc", "OMX.hisi.video.decoder.hevc",
            "OMX.qcom.video.decoder.avc", "OMX.MTK.VIDEO.DECODER.AVC",
            "OMX.amlogic.avc.decoder.awesome", "OMX.SEC.AVC.Decoder",
            "c2.qti.hevc.decoder", "c2.amlogic.avc.decoder", "arc.video.decoder.avc",
            "OMX.future.vendor.decoder.avc",
        )) assertTrue(codec, LegacyVideoDecoderPolicy.allowed(codec))
    }

    @Test fun knownSoftwareImplementationsAreRejected() {
        for (codec in listOf(
            "OMX.google.h264.decoder", "OMX.ffmpeg.video.decoder",
            "OMX.SEC.AVC.SW.Decoder", "OMX.qcom.video.decoder.hevcswvdec",
            "c2.android.avc.decoder", "c2.google.hevc.decoder",
        )) assertFalse(codec, LegacyVideoDecoderPolicy.allowed(codec))
    }

    @Test fun unrecognizedComponentNamesAreRejected() {
        for (codec in listOf("", "decoder.avc", "google.avc.decoder", "unknown"))
            assertFalse(codec, LegacyVideoDecoderPolicy.allowed(codec))
    }

    @Test fun classificationIsCaseInsensitiveAndIndependentOfDeviceLocale() {
        val previous = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue(LegacyVideoDecoderPolicy.allowed("OMX.HISI.VIDEO.DECODER.AVC"))
            assertFalse(LegacyVideoDecoderPolicy.allowed("C2.ANDROID.AVC.DECODER"))
            assertFalse(LegacyVideoDecoderPolicy.allowed("OMX.QCOM.VIDEO.DECODER.HEVCSWVDEC"))
        } finally {
            Locale.setDefault(previous)
        }
    }
}
