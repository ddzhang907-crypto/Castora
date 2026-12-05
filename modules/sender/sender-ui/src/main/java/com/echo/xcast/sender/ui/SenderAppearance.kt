package com.echo.xcast.sender.ui

import android.content.Context
import android.graphics.*
import android.graphics.drawable.Drawable
import android.net.Uri
import kotlinx.coroutines.*
import com.echo.xcast.ui.assets.*
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Button
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Semantic appearance values, never used as session or navigation state. */
data class SenderThemeSpec(val background: Int = 0xfff5f6f8.toInt(), val card: Int = Color.WHITE,
    val text: Int = 0xff202532.toInt(), val accent: Int = 0xff334e83.toInt(),
    val secondaryText: Int = 0xff525d70.toInt(), val backgroundImage: Bitmap? = null,
    val assets: VisualAssets = VisualAssets.DEFAULT) {
    val onAccent: Int get() = if (androidx.core.graphics.ColorUtils.calculateContrast(Color.WHITE, accent) >= 4.5) Color.WHITE else 0xff131a24.toInt()
    companion object {
        fun system(context: Context) = SenderThemeSpec(
            background = context.getColor(R.color.sender_surface_page),
            card = context.getColor(R.color.sender_surface_card),
            text = context.getColor(R.color.sender_text_primary),
            accent = context.getColor(R.color.sender_accent),
            secondaryText = context.getColor(R.color.sender_text_secondary),
        )
    }
}

internal fun View.styleSenderButton(theme: SenderThemeSpec, primary: Boolean = false) {
    val radius = 24 * resources.displayMetrics.density
    fun shape(color: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = radius }
    val fill = android.graphics.drawable.StateListDrawable().apply {
        addState(intArrayOf(-android.R.attr.state_enabled), shape(theme.card))
        addState(intArrayOf(android.R.attr.state_focused), shape(androidx.core.graphics.ColorUtils.blendARGB(theme.card, theme.accent, .16f)))
        addState(intArrayOf(), shape(if (primary) theme.accent else theme.card))
    }
    backgroundTintList = null
    background = android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf(
        androidx.core.graphics.ColorUtils.setAlphaComponent(theme.accent, 35)), fill, shape(Color.WHITE))
    if (this is TextView) setTextColor(android.content.res.ColorStateList(arrayOf(
        intArrayOf(-android.R.attr.state_enabled), intArrayOf(android.R.attr.state_focused), intArrayOf()),
        intArrayOf(theme.secondaryText, theme.text, if (primary) theme.onAccent else theme.text)))
}

object SenderThemeAssets {
    fun from(pack: VisualThemePack) = SenderThemeSpec(pack.palette.background, pack.palette.surface,
        pack.palette.text, pack.palette.accent, pack.palette.secondary, assets = pack.assets)
    /** A missing, revoked or undecodable asset falls back to the palette without breaking the UI. */
    suspend fun load(context: Context, uri: Uri?, palette: SenderThemeSpec = SenderThemeSpec()): SenderThemeSpec =
        withContext(Dispatchers.IO) {
            if (uri == null) return@withContext palette.copy(backgroundImage = null)
            try {
                val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val max = maxOf(info.size.width, info.size.height)
                    if (max > 2048) decoder.setTargetSize((info.size.width * 2048L / max).toInt().coerceAtLeast(1),
                        (info.size.height * 2048L / max).toInt().coerceAtLeast(1))
                }
                ensureActive(); palette.copy(backgroundImage = bitmap)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { palette.copy(backgroundImage = null) }
        }
}

/** Owned by the application, shared by home, media controls and mirror settings. */
class SenderAppearanceController {
    private val mutable = MutableStateFlow(SenderThemeSpec())
    val appearance = mutable.asStateFlow()
    private var custom = false
    fun apply(theme: SenderThemeSpec) { custom = true; mutable.value = theme }
    fun apply(pack: VisualThemePack) = apply(SenderThemeAssets.from(pack))
    fun updateSystem(context: Context) { if (!custom) mutable.value = SenderThemeSpec.system(context) }
}

fun View.applySenderAppearance(theme: SenderThemeSpec) {
    backgroundTintList = null
    background = SenderBackdrop(context, theme)
    fun bind(view: View) {
        if (view is TextView) view.setTextColor(theme.text)
        if (view is Button) view.styleSenderButton(theme)
        if (view is ViewGroup) for (i in 0 until view.childCount) bind(view.getChildAt(i))
    }
    bind(this)
    applyVisualAssets(theme.assets, theme.secondaryText, theme.text)
}

internal class SenderBackdrop(context: Context, private val theme: SenderThemeSpec) : Drawable() {
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val bundled = theme.assets.backdrop(context, VisualRole.SENDER_BACKDROP)
    override fun draw(canvas: Canvas) {
        canvas.drawColor(theme.background)
        val bitmap = theme.backgroundImage?.takeUnless { it.isRecycled }
        if (bitmap == null) {
            if (VisualRole.SENDER_BACKDROP in theme.assets.replacements) { bundled.bounds = bounds; bundled.draw(canvas) }
            return
        }
        if (bounds.isEmpty) return
        val scale = maxOf(bounds.width().toFloat() / bitmap.width, bounds.height().toFloat() / bitmap.height)
        val w = bitmap.width * scale; val h = bitmap.height * scale
        val left = bounds.exactCenterX() - w / 2; val top = bounds.exactCenterY() - h / 2
        canvas.drawBitmap(bitmap, null, RectF(left, top, left + w, top + h), paint)
        // Preserve text contrast for arbitrary replacement images.
        canvas.drawColor(0x6612161d)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.OPAQUE
}
