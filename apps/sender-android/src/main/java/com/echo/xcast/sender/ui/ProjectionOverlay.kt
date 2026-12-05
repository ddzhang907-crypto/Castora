package com.echo.xcast.sender.ui

import com.echo.xcast.sender.MainActivity
import com.echo.xcast.sender.ProjectionService
import com.echo.xcast.sender.R
import com.echo.xcast.sender.SenderState

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.content.*
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.provider.Settings
import android.view.*
import android.widget.*
import kotlin.math.abs

/** Small, visible controls owned by the existing mediaProjection foreground service. Main thread only. */
internal class ProjectionOverlay(private val context: Context, private val action: (String, Boolean) -> Unit) : AutoCloseable {
    private val windows = context.getSystemService(WindowManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val ops = context.getSystemService(AppOpsManager::class.java)
    private var root: LinearLayout? = null
    private var state = SenderState()
    private var appVisible = true
    private var closed = false
    private var x = -1
    private var y = -1
    private val watcher = AppOpsManager.OnOpChangedListener { _, pkg ->
        if (pkg == context.packageName) main.post { reconcile() }
    }
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_CONFIGURATION_CHANGED) hide()
            reconcile()
            // Some keyguards finish dismissing after SCREEN_ON; USER_PRESENT is the
            // normal trigger, with one bounded recheck for that transition race.
            if (intent?.action == Intent.ACTION_SCREEN_ON) main.postDelayed({ reconcile() }, 500)
        }
    }
    init {
        ops.startWatchingMode(AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, context.packageName, watcher)
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON).apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_CONFIGURATION_CHANGED)
        }
        // All four actions are protected system broadcasts. Unlock may originate
        // in the OEM SystemUI UID, which NOT_EXPORTED would exclude.
        if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(screen, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("DEPRECATION") context.registerReceiver(screen, filter)
    }
    fun update(next: SenderState, visible: Boolean) { state = next; appVisible = visible; reconcile() }
    private fun reconcile() {
        if (closed) return
        val show = state.active && !appVisible && Settings.canDrawOverlays(context) &&
            !context.getSystemService(KeyguardManager::class.java).isKeyguardLocked &&
            context.getSystemService(PowerManager::class.java).isInteractive
        if (!show) { hide(); return }
        if (root == null) runCatching { show() }.onFailure { hide() }
        root?.findViewWithTag<Button>("audio")?.text = context.getString(if (state.audio) R.string.overlay_mute else R.string.overlay_unmute)
    }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
    private fun background(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }
    @SuppressLint("ClickableViewAccessibility") // A tap explicitly calls performClick; movement is not a click.
    private fun show() {
        val bounds = ProjectionService.displaySize(context)
        if (x < 0) x = bounds.first - dp(56)
        if (y < 0) y = bounds.second / 3
        val params = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = this@ProjectionOverlay.x; y = this@ProjectionOverlay.y }
        val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        root = layout
        val ball = ProjectionWaveButton(context).apply {
            background = background(Color.rgb(157, 220, 255), 24)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            contentDescription = context.getString(R.string.overlay_controls)
            elevation = dp(6).toFloat()
        }
        layout.addView(ball, LinearLayout.LayoutParams(dp(48), dp(48)))
        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE
            background = background(Color.rgb(29, 37, 48), 16); setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        layout.addView(panel, LinearLayout.LayoutParams(dp(200), -2).apply { topMargin = dp(8) })
        fun clamp() {
            val size = ProjectionService.displaySize(context)
            params.x = params.x.coerceIn(0, (size.first - if (panel.visibility == View.VISIBLE) dp(200) else dp(48)).coerceAtLeast(0))
            params.y = params.y.coerceIn(dp(24), (size.second - if (panel.visibility == View.VISIBLE) dp(232) else dp(80)).coerceAtLeast(dp(24)))
            x = params.x; y = params.y
            runCatching { windows.updateViewLayout(layout, params) }.onFailure { hide() }
        }
        fun button(label: Int, tag: String? = null, click: () -> Unit) {
            panel.addView(Button(context).apply {
                text = context.getString(label); this.tag = tag; isAllCaps = false
                backgroundTintList = ColorStateList.valueOf(Color.rgb(48, 62, 80))
                setTextColor(Color.WHITE); setOnClickListener { click() }
            }, LinearLayout.LayoutParams(-1, dp(48)))
        }
        button(R.string.overlay_return) {
            runCatching { context.startActivity(Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
        }
        button(R.string.overlay_mute, "audio") {
            if (!state.audio && context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                context.startActivity(Intent(context, MainActivity::class.java).setAction(MainActivity.ENABLE_AUDIO)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            } else action(ProjectionService.AUDIO, !state.audio)
        }
        button(R.string.stop_mirror) { action(ProjectionService.STOP, false); hide() }
        ball.setOnClickListener { panel.visibility = if (panel.visibility == View.VISIBLE) View.GONE else View.VISIBLE; clamp() }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        ball.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; startX = params.x; startY = params.y; dragging = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX; val dy = event.rawY - downY
                    if (abs(dx) > slop || abs(dy) > slop) dragging = true
                    if (dragging) { panel.visibility = View.GONE; params.x = startX + dx.toInt(); params.y = startY + dy.toInt(); clamp() }
                }
                MotionEvent.ACTION_UP -> if (!dragging) ball.performClick() else {
                    params.x = if (params.x < ProjectionService.displaySize(context).first / 2) dp(8) else ProjectionService.displaySize(context).first - dp(56)
                    clamp()
                }
                MotionEvent.ACTION_CANCEL -> dragging = false
            }
            true
        }
        windows.addView(layout, params)
        clamp()
    }
    private fun hide() { root?.let { runCatching { windows.removeViewImmediate(it) } }; root = null }
    override fun close() {
        closed = true; main.removeCallbacksAndMessages(null); hide()
        ops.stopWatchingMode(watcher); context.unregisterReceiver(screen)
    }
}
