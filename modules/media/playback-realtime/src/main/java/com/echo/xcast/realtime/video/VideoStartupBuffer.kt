package com.echo.xcast.realtime.video

import com.echo.xcast.api.SampleInfo
import com.echo.xcast.api.SampleStreamLease

/** TS-only acknowledgements of actual codec input and output, independent of diagnostics/UI. */
internal interface VideoStartupLease : SampleStreamLease {
    fun videoSampleSubmitted(info: SampleInfo)
    fun videoFrameDecoded(streamEpoch: Long)
    fun requestVideoKeyFrame() = Unit
}
