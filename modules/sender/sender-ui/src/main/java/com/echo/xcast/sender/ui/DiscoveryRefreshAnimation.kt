package com.echo.xcast.sender.ui

import android.view.View
import android.view.animation.Animation
import android.view.animation.LinearInterpolator
import android.view.animation.RotateAnimation

/** Rotate only the refresh control while its host is discovering devices. */
internal fun View.showDiscoveryProgress(searching: Boolean) {
    isEnabled = !searching
    alpha = 1f
    if (searching && animation == null) {
        startAnimation(RotateAnimation(0f, 360f, Animation.RELATIVE_TO_SELF, .5f,
            Animation.RELATIVE_TO_SELF, .5f).apply {
            duration = 800
            repeatCount = Animation.INFINITE
            interpolator = LinearInterpolator()
        })
    } else if (!searching) clearAnimation()
}
