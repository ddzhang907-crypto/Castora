package com.echo.xcast.ui.assets

import android.graphics.Color

/** Functional colors stay independent of the brand accent and custom theme packs. */
data class StatusColors(val success: Int, val warning: Int, val error: Int) {
    companion object {
        fun on(background: Int): StatusColors = if (Color.luminance(background) < .5f)
            StatusColors(0xff8bd7a3.toInt(), 0xfff2d27d.toInt(), 0xffffb4ab.toInt())
        else StatusColors(0xff237845.toInt(), 0xff795900.toInt(), 0xffb4232d.toInt())
    }
}
