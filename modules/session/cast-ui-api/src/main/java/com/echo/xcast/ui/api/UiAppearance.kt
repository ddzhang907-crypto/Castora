package com.echo.xcast.ui.api

import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.CompoundButton
import android.widget.SeekBar
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.ColorUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import com.echo.xcast.ui.assets.*

enum class UiAssetRole { HOME_BACKGROUND, MUSIC_BACKGROUND, MUSIC_PLACEHOLDER, BRAND_MARK }
data class UiColors(val background: Int = 0xff131a24.toInt(), val surface: Int = 0xff202c3b.toInt(),
    val text: Int = 0xfff1f5fa.toInt(), val secondary: Int = 0xffb0bccd.toInt(),
    val accent: Int = 0xffa4c6f4.toInt(), val onAccent: Int = 0xff131a24.toInt(),
    val focusCore: Int = 0xfff1f5fa.toInt(), val focusHalo: Int = 0xffa4c6f4.toInt())
data class UiAppearance(val id: String = "default", val revision: Long = 0,
    val colors: UiColors = UiColors(), val images: Map<UiAssetRole, Bitmap> = emptyMap(),
    val assets: VisualAssets = VisualAssets.DEFAULT)
interface AppearanceSource {
    val appearance: StateFlow<UiAppearance>
    companion object { val DEFAULT = object : AppearanceSource {
        override val appearance = MutableStateFlow(UiAppearance())
    } }
}

interface AppearanceView { fun onAppearanceChanged(appearance: UiAppearance) }
fun SwitchCompat.applySwitchColors(colors: UiColors) {
    val onTrack = context.getColor(R.color.xcast_switch_on_track)
    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
    thumbTintList = ColorStateList.valueOf(context.getColor(R.color.xcast_switch_thumb))
    trackTintList = ColorStateList(states, intArrayOf(onTrack, ColorUtils.blendARGB(colors.surface, colors.secondary, .32f)))
}

fun View.applyAppearanceBackground(theme: UiAppearance, role: UiAssetRole) {
    backgroundTintList = null
    val asset = if (role == UiAssetRole.MUSIC_BACKGROUND) VisualRole.MUSIC_BACKDROP else VisualRole.HOME_BACKDROP
    background = theme.images[role]?.let(::CoverBackground)
        ?: if (asset in theme.assets.replacements) theme.assets.backdrop(context, asset)
        else android.graphics.drawable.ColorDrawable(theme.colors.background)
}
/** Applies only receiver chrome. Media ImageViews and playback surfaces are never tinted. */
fun View.applyAppearance(theme: UiAppearance, page: Boolean = false) {
    val c = theme.colors
    val states = arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf())
    if (page) applyAppearanceBackground(theme, UiAssetRole.HOME_BACKGROUND)
    fun bind(view: View) {
        if (view is TextView) {
            val secondary = view.getTag(R.id.xcast_theme_secondary) as? Boolean ?: (
                view.currentTextColor == view.context.getColor(R.color.xcast_secondary)).also {
                view.setTag(R.id.xcast_theme_secondary, it)
            }
            view.setTextColor(if (view.isFocusable) ColorStateList(states,
                intArrayOf(c.onAccent, c.text, if (secondary) c.secondary else c.text))
                else ColorStateList.valueOf(if (secondary) c.secondary else c.text))
            view.compoundDrawableTintList = ColorStateList(states, intArrayOf(c.onAccent, c.text, c.secondary))
        }
        if (view !== this && view.background != null && view !is android.widget.ImageView && view.isFocusable)
            view.backgroundTintList = ColorStateList(states, intArrayOf(c.accent, c.surface, c.surface))
        if (view is CompoundButton) view.buttonTintList = ColorStateList.valueOf(c.accent)
        if (view is SwitchCompat) view.applySwitchColors(c)
        if (view is SeekBar) {
            view.progressBackgroundTintList = ColorStateList.valueOf(
                ColorUtils.blendARGB(c.surface, c.secondary, .46f))
            view.progressTintList = ColorStateList.valueOf(c.accent)
            view.thumbTintList = ColorStateList.valueOf(c.accent)
        }
        if (view is ViewGroup) for (i in 0 until view.childCount) bind(view.getChildAt(i))
        if (view is AppearanceView) view.onAppearanceChanged(theme)
    }
    bind(this)
    applyVisualAssets(theme.assets, c.secondary, c.onAccent)
}
private class CoverBackground(private val bitmap: Bitmap) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    override fun draw(canvas: Canvas) {
        val scale = maxOf(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
        val w = bitmap.width * scale; val h = bitmap.height * scale
        val x = bounds.exactCenterX() - w / 2; val y = bounds.exactCenterY() - h / 2
        val save = canvas.save()
        canvas.clipRect(bounds)
        canvas.drawBitmap(bitmap, null, RectF(x, y, x + w, y + h), paint)
        canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
