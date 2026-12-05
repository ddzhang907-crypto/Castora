package com.echo.xcast.sender

import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage

/** Launch as an explicit foreground shell action on devices that block background test starts. */
internal class ForegroundSenderUiScenario private constructor(private val activity: SenderUiTestActivity) : AutoCloseable {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    fun onActivity(block: (SenderUiTestActivity) -> Unit) = instrumentation.runOnMainSync { block(activity) }
    override fun close() {
        onActivity { it.finish() }
        instrumentation.waitForIdleSync()
    }

    companion object {
        fun launch(): ForegroundSenderUiScenario {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val component = "${instrumentation.targetContext.packageName}/${SenderUiTestActivity::class.java.name}"
            instrumentation.uiAutomation.executeShellCommand("am start -W -n $component").use { descriptor ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
            }
            val deadline = SystemClock.uptimeMillis() + 5_000
            while (SystemClock.uptimeMillis() < deadline) {
                var found: SenderUiTestActivity? = null
                instrumentation.runOnMainSync {
                    found = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<SenderUiTestActivity>().firstOrNull()
                }
                found?.let { return ForegroundSenderUiScenario(it) }
                SystemClock.sleep(50)
            }
            error("Foreground sender UI test activity did not resume")
        }
    }
}
