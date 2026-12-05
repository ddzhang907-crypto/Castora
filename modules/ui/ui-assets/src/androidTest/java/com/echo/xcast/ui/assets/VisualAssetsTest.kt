package com.echo.xcast.ui.assets

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VisualAssetsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun bundledPacksContainEveryRoleAndDecodeWithinBudget() = runBlocking {
        for (name in listOf("midnight", "sand")) {
            val pack = VisualThemePacks.bundled(context, name)
            assertEquals(VisualRole.entries.toSet(), pack.assets.replacements.keys)
            assertTrue(pack.fallback.isEmpty())
            assertTrue(pack.assets.replacements.values.sumOf { it.bitmap.width.toLong() * it.bitmap.height } <= 16_000_000)
            VisualRole.entries.forEach { assertNotNull(pack.assets.drawable(context, it)) }
            assertTrue(pack.assets.usesTint(VisualRole.CAST))
            val icon = pack.assets.drawable(context, VisualRole.CAST, android.content.res.ColorStateList.valueOf(pack.palette.accent))
            val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, 96, 96); icon.draw(Canvas(image))
            val pixels = IntArray(96 * 96); image.getPixels(pixels, 0, 96, 0, 0, 96, 96)
            assertTrue("Theme tint must reach opaque icon pixels", pixels.any { it == pack.palette.accent })
            assertFalse("The warm pack must not keep blue icon pixels", name == "sand" && pixels.any { it == 0xff9ddcff.toInt() })
        }
    }

    @Test fun badFilesAndTraversalFallBackIndividually() = runBlocking {
        val directory = File(context.cacheDir, "theme-fallback").apply { mkdirs() }
        try {
            File(directory, "invalid.png").writeText("not a PNG")
            File(directory, "theme.json").writeText("""{"schema":1,"id":"partial","assets":{
                "home_backdrop":{"file":"missing.png"},"brand_sender":{"file":"../outside.png"},
                "film":{"file":"invalid.png"},"future_asset":{"file":"ignored.png"}}}""")
            val pack = VisualThemePacks.directory(directory)
            assertEquals(setOf(VisualRole.HOME_BACKDROP, VisualRole.BRAND_SENDER, VisualRole.FILM), pack.fallback)
            assertTrue(pack.assets.replacements.isEmpty())
            assertNotNull(pack.assets.drawable(context, VisualRole.HOME_BACKDROP))
        } finally { directory.deleteRecursively() }
    }

    @Test fun rebindingChangesChromeAndPreservesRealMedia() {
        instrumentation.runOnMainSync {
            val themedContext = android.view.ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat)
            val root = LinearLayout(themedContext)
            val icon = TextView(themedContext).apply { setVisualIcon(VisualRole.PHOTO) }
            val decoration = ThemeAssetView(themedContext).apply { role = VisualRole.HOME_ILLUSTRATION }
            val media = ImageView(themedContext).apply { setImageDrawable(android.graphics.drawable.ColorDrawable(Color.GREEN)) }
            val original = media.drawable
            root.addView(icon); root.addView(decoration); root.addView(media)
            val bitmap = Bitmap.createBitmap(13, 71, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            val assets = VisualAssets(mapOf(VisualRole.PHOTO to VisualBitmap(bitmap), VisualRole.HOME_ILLUSTRATION to VisualBitmap(bitmap)))
            root.applyVisualAssets(assets, Color.BLUE)
            assertSame(original, media.drawable)
            assertSame(bitmap, (decoration.drawable as android.graphics.drawable.BitmapDrawable).bitmap)
            assertNotNull(icon.compoundDrawablesRelative[0])
            decoration.role = VisualRole.PHOTO
            decoration.render(VisualAssets(mapOf(VisualRole.PHOTO to VisualBitmap(bitmap, tint = true))),
                android.content.res.ColorStateList.valueOf(Color.BLUE))
            decoration.layout(0, 0, 40, 40)
            val rendered = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
            decoration.draw(Canvas(rendered))
            assertEquals("AppCompat must preserve the theme tint after drawable binding", Color.BLUE, rendered.getPixel(20, 20))
            // Arbitrary portrait replacements remain valid in a landscape background.
            assets.backdrop(themedContext, VisualRole.HOME_ILLUSTRATION).apply {
                setBounds(0, 0, 320, 180)
                draw(Canvas(Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)))
            }
            root.applyVisualAssets(VisualAssets.DEFAULT, Color.WHITE)
            assertSame(original, media.drawable)
            assertTrue(decoration.drawable.intrinsicWidth > 13)
        }
    }
}
