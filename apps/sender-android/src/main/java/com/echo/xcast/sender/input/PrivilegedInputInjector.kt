package com.echo.xcast.sender.input

import com.echo.xcast.wire.InputCapabilities
import com.echo.xcast.wire.InputEvent
import com.echo.xcast.wire.InputGeometry
import com.echo.xcast.wire.InputPoint

import android.os.SystemClock
import android.view.*
import com.echo.xcast.wire.*

/** Only the platform adapter knows hidden Android APIs and Android event codes. */
internal class PrivilegedInputInjector(private val manager: Any) : InputInjector {
    private val injection = manager.javaClass.getMethod("injectInputEvent", android.view.InputEvent::class.java, Int::class.javaPrimitiveType)
    override val capabilities = InputCapabilities("touch", 10, false, false, setOf("back", "home", "recents"))
    private val keys = linkedMapOf<Int, Long>()
    private var points = emptyList<InputPoint>()
    private var downAt = 0L
    private var lastGeometry: InputGeometry? = null
    private fun dispatch(event: android.view.InputEvent) {
        try { check(injection.invoke(manager, event, 0) == true) { "Input injection denied" } }
        finally { if (event is MotionEvent) event.recycle() }
    }
    @Synchronized override fun inject(event: com.echo.xcast.wire.InputEvent, geometry: InputGeometry) {
        lastGeometry = geometry
        when (event.kind) {
            "touch" -> {
                val incoming = event.points
                if (event.action == "down" && points.isEmpty()) downAt = SystemClock.uptimeMillis()
                val index = incoming.indexOfFirst { it.id == event.changedId }
                val action = when (event.action) {
                    "down" -> if (incoming.size == 1) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN or (index shl 8)
                    "up" -> if (incoming.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP or (index shl 8)
                    "cancel" -> MotionEvent.ACTION_CANCEL
                    else -> MotionEvent.ACTION_MOVE
                }
                motion(action, if (incoming.isEmpty()) points else incoming, geometry)
                points = when (event.action) { "up" -> incoming.filter { it.id != event.changedId }; "cancel" -> emptyList(); else -> incoming }
            }
            "action" -> {
                val code = when (event.action) { "back" -> KeyEvent.KEYCODE_BACK; "home" -> KeyEvent.KEYCODE_HOME; else -> KeyEvent.KEYCODE_APP_SWITCH }
                key(code, true); key(code, false)
            }
            "reset" -> reset()
        }
    }
    private fun key(code: Int, pressed: Boolean) {
        val now = SystemClock.uptimeMillis()
        val at = if (pressed) now.also { keys[code] = it } else keys[code] ?: return
        dispatch(KeyEvent(at, now, if (pressed) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, code, 0, 0,
            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        if (!pressed) keys.remove(code)
    }
    private fun motion(action: Int, contacts: List<InputPoint>, geometry: InputGeometry) {
        if (contacts.isEmpty()) return
        val props = contacts.map { MotionEvent.PointerProperties().apply { id = it.id; toolType = MotionEvent.TOOL_TYPE_FINGER } }.toTypedArray()
        val coords = contacts.map { point -> MotionEvent.PointerCoords().apply {
            val mapped = geometry.map(point); x = mapped.first; y = mapped.second
            pressure = if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) 0f else 1f
            size = 1f
        } }.toTypedArray()
        dispatch(MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, contacts.size, props, coords, 0,
            0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0))
    }
    @Synchronized override fun reset() {
        keys.keys.toList().forEach { runCatching { key(it, false) } }
        lastGeometry?.let { geometry ->
            runCatching {
                motion(MotionEvent.ACTION_CANCEL, points, geometry)
            }
        }
        keys.clear(); points = emptyList()
    }
}
