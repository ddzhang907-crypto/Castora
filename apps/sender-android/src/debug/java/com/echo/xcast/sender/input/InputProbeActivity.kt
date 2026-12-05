package com.echo.xcast.sender.input

import android.app.Activity
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import androidx.appcompat.widget.AppCompatTextView
import java.util.concurrent.LinkedBlockingQueue

/** Debug-only input target restricted to shell/system by DUMP. Tests never tap another app. */
class InputProbeActivity : Activity() {
    data class Touch(val action: Int, val ids: List<Int>, val downTime: Long)
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        events.clear()
        target = object : AppCompatTextView(this) {
            override fun onTouchEvent(event: MotionEvent): Boolean {
                events.offer(Touch(event.actionMasked, (0 until event.pointerCount).map(event::getPointerId), event.downTime))
                return true
            }
        }.apply {
            text = "XCast 输入验证\n\n测试只操作这个页面，完成后自动关闭。"
            textSize = 22f; gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xff15324a.toInt()); setTextColor(0xffffffff.toInt())
        }
        setContentView(target)
        current = this
    }
    override fun onDestroy() { if (current === this) current = null; super.onDestroy() }
    companion object {
        val events = LinkedBlockingQueue<Touch>()
        @Volatile var current: InputProbeActivity? = null
        @Volatile var target: View? = null
    }
}
