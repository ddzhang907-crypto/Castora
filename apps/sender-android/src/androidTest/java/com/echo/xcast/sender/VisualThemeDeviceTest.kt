package com.echo.xcast.sender

import android.graphics.Bitmap
import android.app.Activity
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.ui.SenderThemeSpec
import com.echo.xcast.ui.assets.VisualThemePacks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VisualThemeDeviceTest {
    @Test fun themeReachesHomeAndMirrorWithoutChangingCastingState() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as SenderApplication
        val before = app.mediaRuntime.controller.state.value
        fun screenshot(name: String) {
            instrumentation.waitForIdleSync()
            Thread.sleep(350)
            val directory = File(app.getExternalFilesDir(null), "visual-preview").apply { mkdirs() }
            val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot())
            File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
        try {
            val activity = launchForeground(SenderActivity::class.java)
            try {
                screenshot("sender-midnight")
                val pack = VisualThemePacks.bundled(app, "sand")
                assertTrue(pack.fallback.isEmpty())
                app.appearance.apply(pack)
                screenshot("sender-sand")
                instrumentation.runOnMainSync {
                    val button = activity.findViewById<android.widget.ImageButton>(com.echo.xcast.sender.ui.R.id.refreshDevices)
                    val drawable = requireNotNull(button.drawable)
                    val bitmap = Bitmap.createBitmap(drawable.bounds.width(), drawable.bounds.height(), Bitmap.Config.ARGB_8888)
                    drawable.draw(android.graphics.Canvas(bitmap))
                    val pixels = IntArray(bitmap.width * bitmap.height)
                    bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                    assertTrue("Secondary icons must use the theme's secondary color", pixels.any { it == pack.palette.secondary })
                }
                val mirror = launchForeground(MainActivity::class.java)
                try { screenshot("mirror-sand") } finally { instrumentation.runOnMainSync { mirror.finish() } }
                assertEquals(before.generation, app.mediaRuntime.controller.state.value.generation)
            } finally { instrumentation.runOnMainSync { activity.finish() } }
        } finally { app.appearance.apply(SenderThemeSpec()) }
    }

    private fun <T : Activity> launchForeground(type: Class<T>): T {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val component = "${instrumentation.targetContext.packageName}/${type.name}"
        var fromForeground = false
        instrumentation.runOnMainSync {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED).firstOrNull()?.let {
                fromForeground = true
                it.startActivity(android.content.Intent(it, type))
            }
        }
        if (!fromForeground) {
            instrumentation.uiAutomation.executeShellCommand("am start -W -n $component").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
        }
        repeat(100) {
            var activity: T? = null
            instrumentation.runOnMainSync {
                activity = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .firstOrNull { type.isInstance(it) }?.let(type::cast)
            }
            activity?.let { return it }
            android.os.SystemClock.sleep(50)
        }
        error("${type.simpleName} did not resume")
    }
}
