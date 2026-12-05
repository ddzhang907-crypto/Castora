package com.echo.xcast.receiver.control

import com.echo.xcast.api.ReceiverVideoQuality
import com.echo.xcast.api.ReceiverVideoPolicy
import com.echo.xcast.wire.MediaCapabilities

internal fun MediaCapabilities.limitedTo(policy: ReceiverVideoPolicy) = copy(
    video = video.filter { policy.allows(it.mime, it.width, it.height, it.fps) },
)

/** Compatibility entry point: a quality alone does not enable HEVC or 4K. */
internal fun MediaCapabilities.limitedTo(quality: ReceiverVideoQuality) = limitedTo(ReceiverVideoPolicy(quality))
