package com.echo.xcast.sender.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ListView
import com.echo.xcast.sender.api.SenderDevice
import com.echo.xcast.ui.assets.VisualRole
import com.echo.xcast.ui.assets.setVisualIcon

/** The home page's only scroll container. Discovery preserves stable rows and scroll position. */
class InlineDeviceList @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ListView(context, attrs) {
    private var devices = emptyList<SenderDevice>()
    private var selectedId: String? = null
    private var connectedId: String? = null
    private var theme = SenderThemeSpec()
    private var phase = DevicePhase.IDLE
    private var activeDeviceId: String? = null
    private var casting = false
    private val ids = mutableMapOf<String, Long>()
    var select: (SenderDevice) -> Unit = {}
    private val rowHeight get() = maxOf(dp(80), (dp(64) * resources.configuration.fontScale).toInt())
    private val gap get() = dp(8)
    private val rows = object : BaseAdapter() {
        override fun getCount() = devices.size
        override fun getItem(position: Int) = devices[position]
        override fun getItemId(position: Int) = ids.getOrPut(devices[position].id) { ids.size.toLong() }
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView as? FrameLayout ?: FrameLayout(context).apply {
                addView(Button(context, null, 0, R.style.SenderButton), FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            val bottomGap = if (position == devices.lastIndex) 0 else gap
            row.layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, rowHeight + bottomGap)
            row.setPadding(0, 0, 0, bottomGap)
            val device = devices[position]
            val connected = device.id == selectedId
            val statusColors = com.echo.xcast.ui.assets.StatusColors.on(theme.card)
            val statusColor = if (!connected) theme.secondaryText else when (phase) {
                DevicePhase.READY, DevicePhase.CASTING -> statusColors.success
                DevicePhase.FAILED -> statusColors.error
                else -> theme.secondaryText
            }
            val caption = context.getString(if (device.id == activeDeviceId) R.string.sender_stop_direct else if (connected) when (phase) {
                DevicePhase.CONNECTING -> R.string.sender_connecting_inline
                DevicePhase.READY -> R.string.sender_selected_ready
                DevicePhase.CASTING -> R.string.sender_casting_inline
                DevicePhase.STOPPING -> R.string.sender_stopping_inline
                DevicePhase.FAILED -> R.string.sender_failed_inline
                else -> R.string.sender_available_device
            } else if (casting) R.string.sender_switch_device
                else if (device.mirrorPort == null) R.string.sender_media_device else R.string.sender_available_device)
            (row.getChildAt(0) as Button).apply {
                text = SpannableString("${device.name}\n$caption").apply {
                    setSpan(RelativeSizeSpan(.8f), device.name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(ForegroundColorSpan(statusColor),
                        device.name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                isAllCaps = false; textSize = 16f; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                setTextColor(theme.text); backgroundTintList = null
                isSelected = device.id == selectedId
                styleSenderButton(theme)
                setVisualIcon(if (device.id == activeDeviceId) VisualRole.STOP else if (connected && phase == DevicePhase.READY) VisualRole.CHECK else VisualRole.DISPLAY,
                    24, assets = theme.assets, tint = android.content.res.ColorStateList.valueOf(statusColor))
                setOnClickListener { select(device) }
                isEnabled = phase != DevicePhase.STOPPING
            }
            return row
        }
    }

    init {
        divider = null; dividerHeight = 0
        isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = true
        overScrollMode = OVER_SCROLL_IF_CONTENT_SCROLLS
        adapter = rows
    }

    fun render(values: List<SenderDevice>, selected: SenderDevice?, connected: String?, value: SenderThemeSpec,
        state: DevicePhase = if (connected != null) DevicePhase.READY else DevicePhase.IDLE, active: Boolean = false, activeId: String? = null) {
        if (devices == values && selectedId == selected?.id && connectedId == connected && theme == value && phase == state && casting == active && activeDeviceId == activeId) return
        val firstId = devices.getOrNull(firstVisiblePosition)?.id
        val offset = getChildAt(0)?.top ?: 0
        devices = values; selectedId = selected?.id; connectedId = connected; theme = value; phase = state; casting = active; activeDeviceId = activeId
        rows.notifyDataSetChanged()
        val index = devices.indexOfFirst { it.id == firstId }
        if (index >= 0) setSelectionFromTop(index, offset)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}

internal fun deviceCapabilities(context: Context, device: SenderDevice) = listOfNotNull(
    context.getString(R.string.sender_text_screen_mirroring).takeIf { device.mirrorPort != null },
    context.getString(R.string.sender_text_media_casting).takeIf { device.description.isNotBlank() },
).joinToString(" · ")
