package com.echo.xcast.ui.assets

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.AppCompatImageView

/** Stable semantic keys shared by Android sender, receiver and exported theme manifests. */
enum class VisualRole(val resource: Int, val monochrome: Boolean = true) {
    BRAND_RECEIVER(R.drawable.xcast_visual_brand_receiver, false),
    BRAND_SENDER(R.drawable.xcast_visual_brand_sender, false),
    HOME_BACKDROP(R.drawable.xcast_visual_home_backdrop, false),
    SENDER_BACKDROP(R.drawable.xcast_visual_sender_backdrop, false),
    MUSIC_BACKDROP(R.drawable.xcast_visual_music_backdrop, false),
    HOME_ILLUSTRATION(R.drawable.xcast_visual_home_illustration, false),
    EMPTY_MEDIA(R.drawable.xcast_visual_empty_media, false),
    MUSIC_PLACEHOLDER(R.drawable.xcast_visual_music_placeholder, false),
    CAST(R.drawable.xcast_visual_cast), DISPLAY(R.drawable.xcast_visual_display),
    WIFI(R.drawable.xcast_visual_wifi), ETHERNET(R.drawable.xcast_visual_ethernet),
    SETTINGS(R.drawable.xcast_visual_settings), APPLE(R.drawable.xcast_visual_apple),
    FILM(R.drawable.xcast_visual_film), LINK(R.drawable.xcast_visual_link), GLOBE(R.drawable.xcast_visual_globe),
    VOLUME(R.drawable.xcast_visual_volume), MUTE(R.drawable.xcast_visual_mute),
    EXPAND(R.drawable.xcast_visual_expand), GRID(R.drawable.xcast_visual_grid),
    CLOSE(R.drawable.xcast_visual_close), PLAY(R.drawable.xcast_visual_play), PAUSE(R.drawable.xcast_visual_pause),
    MUSIC(R.drawable.xcast_visual_music), PHOTO(R.drawable.xcast_visual_photo),
    ARROW(R.drawable.xcast_visual_arrow), CHECK(R.drawable.xcast_visual_check), ALERT(R.drawable.xcast_visual_alert),
    PREVIOUS(R.drawable.xcast_visual_previous), NEXT(R.drawable.xcast_visual_next), STOP(R.drawable.xcast_visual_stop),
    BACK(R.drawable.xcast_visual_back), SEARCH(R.drawable.xcast_visual_search), REFRESH(R.drawable.xcast_visual_refresh);
    val key get() = name.lowercase(java.util.Locale.ROOT)
    companion object { fun fromKey(key: String) = entries.firstOrNull { it.key == key } }
}

data class VisualBitmap(val bitmap: Bitmap, val tint: Boolean = false)
data class VisualAssets(val replacements: Map<VisualRole, VisualBitmap> = emptyMap()) {
    fun usesTint(role: VisualRole) = replacements[role]?.takeUnless { it.bitmap.isRecycled }?.tint ?: role.monochrome
    fun drawable(context: Context, role: VisualRole, tint: ColorStateList? = null): Drawable {
        val replacement = replacements[role]?.takeUnless { it.bitmap.isRecycled }
        val drawable = replacement?.let { BitmapDrawable(context.resources, it.bitmap) }
            ?: requireNotNull(AppCompatResources.getDrawable(context, role.resource)).mutate()
        return if (tint != null && usesTint(role)) TintedAsset(drawable, tint) else drawable
    }
    fun backdrop(context: Context, role: VisualRole): Drawable = CoverAsset(drawable(context, role))
    companion object { val DEFAULT = VisualAssets() }
}

/** Own the tint inside the asset: AppCompat/OEM compound-drawable resets cannot erase it. */
private class TintedAsset(private val source: Drawable, private val colors: ColorStateList) : Drawable() {
    override fun draw(canvas: Canvas) {
        source.bounds = bounds
        source.setTint(colors.getColorForState(state, colors.defaultColor))
        source.draw(canvas)
    }
    override fun isStateful() = colors.isStateful
    override fun onStateChange(state: IntArray): Boolean { invalidateSelf(); return true }
    override fun getIntrinsicWidth() = source.intrinsicWidth
    override fun getIntrinsicHeight() = source.intrinsicHeight
    override fun setAlpha(alpha: Int) { source.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: android.graphics.ColorFilter?) = Unit
    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Draw at a stable aspect ratio regardless of replacement file dimensions. */
private class CoverAsset(private val source: Drawable) : Drawable() {
    override fun draw(canvas: Canvas) {
        val width = source.intrinsicWidth.coerceAtLeast(1); val height = source.intrinsicHeight.coerceAtLeast(1)
        val scale = maxOf(bounds.width().toFloat() / width, bounds.height().toFloat() / height)
        val w = (width * scale).toInt(); val h = (height * scale).toInt()
        val left = bounds.centerX() - w / 2; val top = bounds.centerY() - h / 2
        source.setBounds(left, top, left + w, top + h)
        val save = canvas.save(); canvas.clipRect(bounds); source.draw(canvas); canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) { source.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) { source.colorFilter = colorFilter; invalidateSelf() }
    @Deprecated("Drawable opacity") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}

/** Only decorative chrome uses this class; real media images remain regular ImageViews. */
class ThemeAssetView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : AppCompatImageView(context, attrs) {
    var role: VisualRole = VisualRole.CAST
        set(value) { field = value; render(assets, tint) }
    private var assets = VisualAssets.DEFAULT
    private var tint = ColorStateList.valueOf(0xffa4c6f4.toInt())
    init {
        val typed = context.obtainStyledAttributes(attrs, R.styleable.xcast_VisualView)
        try { role = VisualRole.fromKey(typed.getString(R.styleable.xcast_VisualView_xcast_asset_role).orEmpty()) ?: VisualRole.CAST }
        finally { typed.recycle() }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scaleType = ScaleType.FIT_CENTER
        render(assets, tint)
    }
    fun render(assets: VisualAssets, tint: ColorStateList) {
        this.assets = assets; this.tint = tint
        setImageDrawable(assets.drawable(context, role, tint))
        imageTintList = null
    }
}

private data class IconBinding(val role: VisualRole, val sizeDp: Int, val top: Boolean)
fun TextView.setVisualIcon(role: VisualRole, sizeDp: Int = 24, top: Boolean = false,
    assets: VisualAssets = VisualAssets.DEFAULT, tint: ColorStateList = ColorStateList.valueOf(0xffa4c6f4.toInt())) {
    setTag(R.id.xcast_asset_binding, IconBinding(role, sizeDp, top))
    androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, null)
    val drawable = assets.drawable(context, role, tint)
    val size = (sizeDp * resources.displayMetrics.density).toInt()
    drawable.setBounds(0, 0, size, size)
    compoundDrawablePadding = (12 * resources.displayMetrics.density).toInt()
    setCompoundDrawablesRelative(if (top) null else drawable, if (top) drawable else null, null, null)
}
fun View.applyVisualAssets(assets: VisualAssets, accent: Int, onAccent: Int = 0xff12161d.toInt()) {
    val tint = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(onAccent, accent))
    fun bind(view: View) {
        if (view is ThemeAssetView) view.render(assets, tint)
        val binding = view.getTag(R.id.xcast_asset_binding) as? IconBinding
        if (view is TextView && binding != null) view.setVisualIcon(binding.role, binding.sizeDp, binding.top, assets, tint)
        if (view is ViewGroup) for (i in 0 until view.childCount) bind(view.getChildAt(i))
    }
    bind(this)
}
