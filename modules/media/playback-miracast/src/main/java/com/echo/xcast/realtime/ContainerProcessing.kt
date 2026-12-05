package com.echo.xcast.realtime

import com.echo.xcast.api.MediaInput
import com.echo.xcast.media.ts.PesPayloadProcessor

/** Explicit composition extension; no protocol or cryptographic implementation enters playback. */
interface ContainerProcessing {
    fun accepts(input: MediaInput.ContainerStream): Boolean
    fun open(input: MediaInput.ContainerStream): PesPayloadProcessor
}
