package com.echo.xcast.sender.input

import com.echo.xcast.wire.InputEvent
import com.echo.xcast.wire.InputGeometry
import com.echo.xcast.wire.InputPoint

import android.view.MotionEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.wire.*
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InputInjectorDeviceTest {
    @Test fun systemInputPreservesPointerIdsAndCancelsOnRelease() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("systemInput") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // MIUI blocks background Activity launches by the instrumented app; shell is the explicit test owner.
        val component = android.content.ComponentName(context, InputProbeActivity::class.java).flattenToString()
        instrumentation.uiAutomation.executeShellCommand("am start -W -n $component").use {
            java.io.FileInputStream(it.fileDescriptor).use { stream -> stream.readBytes() }
        }
        val deadline = android.os.SystemClock.uptimeMillis() + 5000
        while (InputProbeActivity.current?.hasWindowFocus() != true && android.os.SystemClock.uptimeMillis() < deadline) Thread.sleep(50)
        val activity = requireNotNull(InputProbeActivity.current) { "Test activity did not open" }
        check(activity.hasWindowFocus()) { "Unlock the test device before input verification" }
        val backend = requireNotNull(SystemInputAccess.create(context)) { "Sender app must hold INJECT_EVENTS" }
        try {
            instrumentation.waitForIdleSync()
            Thread.sleep(400)
            val size = com.echo.xcast.sender.ProjectionService.displaySize(context)
            val geometry = InputGeometry(1, size.first, size.second, size.first, size.second)
            val first = InputPoint(7, .35f, .4f)
            val second = InputPoint(2, .65f, .6f)
            fun send(action: String, changed: Int, points: List<InputPoint>) {
                backend.inject(InputEvent("touch", action, points, changed), geometry)
            }
            fun take() = requireNotNull(InputProbeActivity.events.poll(3, TimeUnit.SECONDS)) { "No injected event reached the test view" }
            send("down", 7, listOf(first))
            val down = take(); assertEquals(MotionEvent.ACTION_DOWN, down.action); assertEquals(listOf(7), down.ids)
            send("down", 2, listOf(first, second))
            val added = take(); assertEquals(MotionEvent.ACTION_POINTER_DOWN, added.action); assertEquals(listOf(7, 2), added.ids)
            assertEquals(down.downTime, added.downTime)
            send("move", 7, listOf(first.copy(x = .4f), second.copy(x = .6f)))
            assertEquals(MotionEvent.ACTION_MOVE, take().action)
            send("up", 2, listOf(first, second))
            assertEquals(MotionEvent.ACTION_POINTER_UP, take().action)
            backend.reset()
            assertEquals(MotionEvent.ACTION_CANCEL, take().action)
            send("down", 7, listOf(first))
            assertEquals(MotionEvent.ACTION_DOWN, take().action)
            backend.close() // Closing the system injector must release a pressed pointer.
            assertEquals(MotionEvent.ACTION_CANCEL, take().action)
        } finally { backend.close(); instrumentation.runOnMainSync { activity.finish() } }
    }
}
