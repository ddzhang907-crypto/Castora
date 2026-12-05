package com.echo.xcast.sender

import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageButton
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.api.*
import com.echo.xcast.sender.ui.SenderScreen
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class DevicePickerDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = SenderDevice("test-tv", "测试电视", "192.0.2.1", "description", 1234)
    private val snapshot = SenderSnapshot(generation = 42, phase = CastPhase.PAUSED, device = device,
        queue = listOf(MediaEntry("content://test/video", "正在投屏的视频", "video/mp4", MediaKind.VIDEO)))
    private val controller = object : SenderController {
        override val state = MutableStateFlow(snapshot)
        private fun unexpected(): Nothing = error("Device discovery must not issue playback commands")
        override suspend fun start(device: SenderDevice, queue: List<MediaEntry>, index: Int, resume: Boolean) = unexpected()
        override suspend fun stop(expected: Long) = unexpected()
        override suspend fun playPause(expected: Long) = unexpected()
        override suspend fun next(expected: Long, direction: Int) = unexpected()
        override suspend fun seek(expected: Long, positionMs: Long) = unexpected()
        override suspend fun volume(expected: Long, value: Int) = unexpected()
        override suspend fun mute(expected: Long, value: Boolean) = unexpected()
        override suspend fun slideshow(expected: Long, enabled: Boolean, seconds: Int, loop: Boolean) = unexpected()
    }
    private val catalog = object : MediaCatalog {
        override suspend fun list(kind: MediaKind, offset: Int, limit: Int) = emptyList<MediaEntry>()
        override suspend fun inspect(uri: String, kind: MediaKind): MediaEntry = error("No media access expected")
        override suspend fun thumbnail(item: MediaEntry): ByteArray? = null
    }
    private fun node(text: String): AccessibilityNodeInfo {
        // Discovery intentionally animates continuously; waiting for global idle can never finish.
        val deadline = android.os.SystemClock.uptimeMillis() + 5_000
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            instrumentation.uiAutomation.rootInActiveWindow
                ?.findAccessibilityNodeInfosByText(text)?.firstOrNull()?.let { return it }
            android.os.SystemClock.sleep(50)
        }
        error("Missing UI text: $text")
    }

    @Test fun inlineListUpdatesInPlaceAndSelectionStillWorks() {
        ForegroundSenderUiScenario.launch().use { scenario ->
            lateinit var screen: SenderScreen
            var picked: SenderDevice? = null
            scenario.onActivity { activity ->
                screen = SenderScreen(activity, controller, catalog)
                activity.setContentView(screen)
                screen.selectDevice = { picked = it; screen.selectedDevice = it; screen.connectedDeviceId = it.id }
            }
            assertNotNull(node("暂未发现设备"))
            scenario.onActivity {
                screen.discoveryState(true)
                screen.devices = listOf(device)
            }
            assertNotNull(node("正在搜索设备"))
            scenario.onActivity { screen.discoveryState(false) }
            assertNotNull(node("已发现 1 台设备"))
            assertTrue(node("测试电视").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertEquals(device, picked); assertEquals(snapshot, controller.state.value) }
            assertNotNull(node("选择一台设备"))
            assertNotNull(node("正在投屏"))
            assertTrue(instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByText("完成").isEmpty())
        }
    }

    @Test fun listUsesAvailableSpaceAndKeepsScrollOnDiscoveryUpdate() {
        ForegroundSenderUiScenario.launch().use { scenario ->
            lateinit var screen: SenderScreen
            val devices = (1..30).map { device.copy(id = "tv-$it", name = "测试电视 $it") }
            scenario.onActivity { activity ->
                screen = SenderScreen(activity, controller, catalog)
                activity.setContentView(screen)
                screen.devices = devices
            }
            assertNotNull(node("测试电视 1"))
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val list = screen.findViewById<android.widget.ListView>(com.echo.xcast.sender.ui.R.id.deviceList)
                assertTrue("List must provide room for accessible device rows", list.height >= 80 * activityDensity(screen))
                assertTrue(list.childCount > 0)
                list.setSelection(20)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                screen.devices = devices.map { it.copy(name = it.name + " 更新") }
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                val list = screen.findViewById<android.widget.ListView>(com.echo.xcast.sender.ui.R.id.deviceList)
                assertTrue(list.firstVisiblePosition > 0)
                assertEquals(snapshot, controller.state.value)
            }
        }
    }

    @Test fun refreshDebouncesAndPreservesSelectedDeviceAndPlaybackAcrossFailure() {
        ForegroundSenderUiScenario.launch().use { scenario ->
            scenario.onActivity { activity ->
                val screen = SenderScreen(activity, controller, catalog)
                activity.setContentView(screen)
                screen.selectedDevice = device; screen.devices = listOf(device)
                var requests = 0
                screen.refreshDevices = { requests++; screen.discoveryState(true) }
                val button = screen.findViewById<ImageButton>(com.echo.xcast.sender.ui.R.id.refreshDevices)
                button.performClick()
                assertEquals(1, requests); assertFalse(button.isEnabled); assertNotNull(button.animation)
                screen.devices = emptyList()
                screen.discoveryState(false, "请连接 Wi-Fi，或开启手机热点")
                assertTrue(button.isEnabled); assertNull(button.animation)
                assertEquals(device, screen.selectedDevice)
                assertEquals(snapshot, controller.state.value)
                button.performClick()
                assertEquals(2, requests)
            }
        }
    }

    @Test fun settingsContainsPermissionsMirrorAndDetailsWithoutRefresh() {
        ForegroundSenderUiScenario.launch().use { scenario ->
            scenario.onActivity { activity ->
                controller.state.value = snapshot.copy(phase = CastPhase.IDLE)
                activity.setContentView(SenderScreen(activity, controller, catalog))
                activity.findViewById<ImageButton>(com.echo.xcast.sender.ui.R.id.settings).performClick()
            }
            assertNotNull(node("管理应用权限"))
            assertNotNull(node("悬浮控制与镜像设置"))
            assertNotNull(node("连接详情"))
            assertTrue(instrumentation.uiAutomation.rootInActiveWindow
                .findAccessibilityNodeInfosByText("重新搜索设备").isEmpty())
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
    }

    private fun activityDensity(screen: SenderScreen) = screen.resources.displayMetrics.density

    @Test fun castingHidesGlobalSettingsAndSelectedDeviceRemainsDirectlyActionable() {
        ForegroundSenderUiScenario.launch().use { scenario ->
            lateinit var screen: SenderScreen
            var clicks = 0
            scenario.onActivity { activity ->
                screen = SenderScreen(activity, controller, catalog)
                screen.devices = listOf(device)
                screen.selectedDevice = device
                screen.connectedDeviceId = device.id
                screen.selectDevice = { clicks++ }
                activity.setContentView(screen)
                assertEquals(android.view.View.GONE, screen.findViewById<ImageButton>(com.echo.xcast.sender.ui.R.id.settings).visibility)
            }
            assertTrue(node("测试电视").performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertEquals(1, clicks) }
            assertTrue(instrumentation.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByText("是否断开连接").isEmpty())
        }
    }
}
