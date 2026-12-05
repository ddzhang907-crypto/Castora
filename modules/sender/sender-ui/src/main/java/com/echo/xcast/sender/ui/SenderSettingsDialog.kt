package com.echo.xcast.sender.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*
import androidx.appcompat.app.AppCompatDialog
import com.echo.xcast.sender.api.SenderDevice
import com.echo.xcast.ui.assets.VisualRole

/** Themed settings and connection information. System navigation remains in the host. */
internal class SenderSettingsDialog(
    private val context: Context,
    private val device: () -> SenderDevice?,
    private val permissions: () -> Unit,
    private val mirrorSettings: () -> Unit,
    private var theme: SenderThemeSpec,
) {
    private val dialog = AppCompatDialog(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }
    private var details = false

    fun show(onDismiss: () -> Unit) {
        dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels * .85).toInt()
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                    else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            }
        }.apply { isFillViewport = false; addView(content) })
        dialog.setOnDismissListener { onDismiss() }
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        dialog.window?.apply {
            setLayout(minOf(context.resources.displayMetrics.widthPixels - dp(32), dp(480)), ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setDimAmount(.6f)
        }
        render()
    }

    fun applyTheme(value: SenderThemeSpec) { theme = value; render() }
    fun dismiss() = dialog.dismiss()

    private fun render() {
        content.removeAllViews()
        dialog.window?.setBackgroundDrawable(shape(theme.background, 24).apply {
            setStroke(dp(1), alpha(theme.secondaryText, 35))
        })
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(context).apply {
            text = context.getString(if (details) R.string.sender_connection_details else R.string.sender_settings_title)
            textSize = 21f; setTypeface(typeface, Typeface.BOLD); setTextColor(theme.text)
        }
        header.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ImageButton(context).apply {
            contentDescription = context.getString(R.string.sender_close_settings)
            tooltipText = contentDescription
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setImageDrawable(icon(VisualRole.CLOSE, 20, theme.secondaryText))
            background = ripple(theme.card, 16)
            setOnClickListener { dismiss() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        content.addView(header)
        content.addView(label(context.getString(if (details) R.string.sender_details_hint else R.string.sender_settings_hint)).apply {
            setPadding(0, dp(4), 0, dp(20))
        })
        if (details) {
            val selected = device()
            if (selected == null) content.addView(label(context.getString(R.string.sender_no_selected_device)))
            else {
                detail(R.string.sender_device_name, selected.name)
                detail(R.string.sender_device_address, selected.address)
                detail(R.string.sender_device_id, selected.id)
            }
            action(R.string.sender_back_to_settings, null, VisualRole.BACK) { details = false; render() }
        } else {
            action(R.string.sender_manage_permissions, R.string.sender_permissions_hint, VisualRole.SETTINGS) { dismiss(); permissions() }
            action(R.string.sender_mirror_settings, R.string.sender_mirror_settings_hint, VisualRole.DISPLAY) { dismiss(); mirrorSettings() }
            action(R.string.sender_connection_details, R.string.sender_connection_details_hint, VisualRole.LINK) { details = true; render() }
            val export = android.content.Intent("com.echo.xcast.action.EXPORT_DIAGNOSTICS").setPackage(context.packageName)
            if (export.resolveActivity(context.packageManager) != null) {
                action(R.string.sender_export_diagnostics, null, VisualRole.SETTINGS) { context.startActivity(export) }
            }
            val help = label(context.getString(R.string.sender_connection_help)).apply {
                setPadding(dp(16), dp(14), dp(16), dp(14)); background = shape(alpha(theme.accent, 15), 16)
                setCompoundDrawablesRelative(icon(VisualRole.WIFI, 22, theme.accent), null, null, null)
                compoundDrawablePadding = dp(12)
            }
            content.addView(help, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        }
    }

    private fun action(title: Int, subtitle: Int?, role: VisualRole, clicked: () -> Unit) {
        val name = context.getString(title)
        val caption = subtitle?.let(context::getString)
        val button = Button(context, null, 0, R.style.SenderButton).apply {
            text = SpannableString(name + (caption?.let { "\n$it" } ?: "")).apply {
                if (caption != null) {
                    setSpan(ForegroundColorSpan(theme.secondaryText), name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    setSpan(RelativeSizeSpan(.78f), name.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            textSize = 16f; gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (caption == null) 52 else 80)
            setTextColor(theme.text); setPadding(dp(14), dp(12), dp(14), dp(12))
            setLineSpacing(dp(3).toFloat(), 1f)
            backgroundTintList = null; background = ripple(theme.card, 16)
            setCompoundDrawablesRelative(icon(role, 24, theme.accent), null,
                if (caption == null) null else icon(VisualRole.ARROW, 16, theme.secondaryText), null)
            compoundDrawablePadding = dp(12)
            setOnClickListener { clicked() }
        }
        content.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    private fun detail(title: Int, value: String) {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(12))
            background = shape(theme.card, 16)
            addView(label(context.getString(title)).apply { textSize = 12f })
            addView(label(value).apply { textSize = 16f; setTextColor(theme.text); setPadding(0, dp(6), 0, 0); setTextIsSelectable(true) })
        }
        content.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })
    }

    private fun label(value: String) = TextView(context).apply { text = value; textSize = 14f; setTextColor(theme.secondaryText); setLineSpacing(dp(3).toFloat(), 1f) }
    private fun icon(role: VisualRole, size: Int, color: Int) = theme.assets.drawable(context, role, ColorStateList.valueOf(color)).apply { setBounds(0, 0, dp(size), dp(size)) }
    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun ripple(color: Int, radius: Int) = RippleDrawable(ColorStateList.valueOf(alpha(theme.accent, 40)), shape(color, radius), shape(Color.WHITE, radius))
    private fun alpha(color: Int, value: Int) = (color and 0x00ffffff) or (value shl 24)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
