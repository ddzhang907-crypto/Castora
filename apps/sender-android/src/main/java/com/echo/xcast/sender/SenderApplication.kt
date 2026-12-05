package com.echo.xcast.sender

import com.echo.xcast.sender.session.SenderMediaRuntime

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import com.echo.xcast.sender.capture.ProjectionHost
import com.echo.xcast.sender.ui.ProjectionOverlay

/** Process visibility, independent of any particular Activity instance or projection session. */
class SenderApplication : Application(), Application.ActivityLifecycleCallbacks {
    val appearance = com.echo.xcast.sender.ui.SenderAppearanceController()
    val mediaRuntime by lazy { SenderMediaRuntime(this) }
    val visible = MutableStateFlow(false)
    private val main = Handler(Looper.getMainLooper())
    private var started = 0
    private val hidden = Runnable { if (started == 0) visible.value = false }
    override fun onCreate() {
        super.onCreate()
        appearance.updateSystem(this)
        registerActivityLifecycleCallbacks(this)
        ProjectionHost.createInput = ::createInputSession
        ProjectionHost.attachOverlay = { context, scope ->
            val overlay = ProjectionOverlay(context) { action, audio ->
                context.startService(android.content.Intent(context, ProjectionService::class.java)
                    .setAction(action).putExtra(ProjectionService.WITH_AUDIO, audio))
            }
            scope.launch {
                combine(ProjectionService.state, visible) { state, shown -> state to shown }
                    .collect { (state, shown) -> overlay.update(state, shown) }
            }
            overlay
        }
    }
    private fun createInputSession(context: android.content.Context, scope: kotlinx.coroutines.CoroutineScope) =
        com.echo.xcast.sender.input.SenderInputSession(context, scope)
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig); appearance.updateSystem(this)
    }
    override fun onActivityStarted(activity: Activity) { started++; main.removeCallbacks(hidden); visible.value = true }
    override fun onActivityStopped(activity: Activity) { started = (started - 1).coerceAtLeast(0); if (started == 0) main.postDelayed(hidden, 300) }
    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
