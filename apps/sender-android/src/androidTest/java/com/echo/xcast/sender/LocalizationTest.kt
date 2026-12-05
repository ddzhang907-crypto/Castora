package com.echo.xcast.sender

import android.content.res.Configuration
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.ui.SenderMessages
import com.echo.xcast.sender.ui.R as UiR
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LocalizationTest {
    @Test fun resourcesAndLegacyMessagesFollowContextWithoutChangingGlobalLocale() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val initialLocale = Locale.getDefault()
        val message = "暂时无法获取播放状态"
        for (language in listOf("en-US", "en-GB", "de-DE", "zh-CN", "zh-TW")) {
            val config = Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            val context = app.createConfigurationContext(config)
            val chinese = language.startsWith("zh")
            assertEquals(language, if (chinese) "选择接收设备" else "Choose receiver", context.getString(UiR.string.sender_text_choose_receiver))
            assertEquals(language, if (chinese) "停止投屏" else "Stop mirroring", context.getString(R.string.stop_mirror))
            val translated = SenderMessages.display(context, message)
            assertEquals(chinese, translated.any { it in '\u4e00'..'\u9fff' })
            assertTrue(SenderMessages.display(context, "接收设备拒绝操作（503）").contains("503"))
            assertTrue(context.getString(UiR.string.sender_text_queue_position, 2, 12).contains("2/12"))
            assertEquals("暂时无法获取播放状态", message)
        }
        assertEquals(initialLocale, Locale.getDefault())
    }
}
