package com.echo.xcast.sender.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatDialog
import com.echo.xcast.ui.assets.VisualRole

/** Shared themed controls and confirmations; session commands remain with the host. */
internal class SenderActionDialog(
    private val context: Context,
    private val title: String,
    private val message: String,
    private val confirm: String,
    private val cancel: String,
    private var theme: SenderThemeSpec,
    private val confirmed: () -> Unit,
) {
    private val dialog = AppCompatDialog(context)
    private val content = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
    }

    fun show(onDismiss: () -> Unit) {
        dialog.supportRequestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = (resources.displayMetrics.heightPixels * .85).toInt()
                val available = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                    else minOf(limit, MeasureSpec.getSize(heightMeasureSpec))
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST))
            }
        }.apply { addView(content) })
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
        header.addView(TextView(context).apply {
            text = title; textSize = 21f; setTypeface(typeface, Typeface.BOLD); setTextColor(theme.text)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(ImageButton(context).apply {
            contentDescription = context.getString(R.string.sender_close_dialog)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            setImageDrawable(theme.assets.drawable(context, VisualRole.CLOSE, ColorStateList.valueOf(theme.secondaryText)))
            background = ripple(theme.card)
            setOnClickListener { dismiss() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        content.addView(header)
        content.addView(TextView(context).apply {
            text = message; textSize = 14f; setTextColor(theme.secondaryText)
            setLineSpacing(dp(3).toFloat(), 1f); setPadding(0, dp(8), 0, dp(20))
        })
        action(confirm, true) { dismiss(); confirmed() }
        action(cancel, false) { dismiss() }
    }

    private fun action(label: String, primary: Boolean, clicked: () -> Unit) {
        content.addView(Button(context, null, 0, R.style.SenderButton).apply {
            text = label; textSize = 16f; isAllCaps = false; minimumHeight = dp(52)
            setTextColor(if (primary) theme.accent else theme.text)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            backgroundTintList = null
            background = ripple(if (primary) alpha(theme.accent, 28) else theme.card)
            setOnClickListener { clicked() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
    }

    private fun shape(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    private fun ripple(color: Int) = RippleDrawable(ColorStateList.valueOf(alpha(theme.accent, 40)), shape(color, 16), shape(Color.WHITE, 16))
    private fun alpha(color: Int, value: Int) = (color and 0x00ffffff) or (value shl 24)
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}
