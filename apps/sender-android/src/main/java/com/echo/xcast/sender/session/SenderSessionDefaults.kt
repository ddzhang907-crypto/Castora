package com.echo.xcast.sender.session

import com.echo.xcast.wire.adaptive.VideoPreference

/** Product defaults for each new cast; temporary audio changes belong to the running service. */
internal object SenderSessionDefaults {
    val videoPreference = VideoPreference.DETAIL
    const val WITH_AUDIO = true
}
