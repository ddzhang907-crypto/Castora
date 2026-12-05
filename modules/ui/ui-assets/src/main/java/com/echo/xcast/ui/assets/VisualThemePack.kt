package com.echo.xcast.ui.assets

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import java.io.InputStream

data class VisualPalette(val background: Int = 0xff131a24.toInt(), val surface: Int = 0xff202c3b.toInt(),
    val text: Int = 0xfff1f5fa.toInt(), val secondary: Int = 0xffb0bccd.toInt(), val accent: Int = 0xffa4c6f4.toInt())
data class VisualThemePack(val id: String, val revision: Long, val palette: VisualPalette,
    val assets: VisualAssets, val fallback: Set<VisualRole>)

/** Local-only pack loader. Missing/bad individual assets fall back to the bundled artwork. */
object VisualThemePacks {
    suspend fun bundled(context: Context, name: String = "midnight"): VisualThemePack {
        require(name.matches(Regex("[a-z0-9_-]+")))
        return load { path -> context.assets.open("xcast/themes/$name/$path") }
    }
    suspend fun directory(directory: File): VisualThemePack {
        val root = directory.canonicalFile
        return load { path ->
            val file = File(root, path).canonicalFile
            require(file.path.startsWith(root.path.trimEnd(File.separatorChar) + File.separator)) {
                "Theme asset is outside its directory"
            }
            file.inputStream()
        }
    }
    private suspend fun load(open: (String) -> InputStream): VisualThemePack = withContext(Dispatchers.IO) {
        val manifest = open("theme.json").use { input ->
            val bytes = input.readBytesLimited(64 * 1024); JSONObject(String(bytes, Charsets.UTF_8))
        }
        require(manifest.getInt("schema") == 1)
        require(manifest.getString("id").isNotBlank() && manifest.optLong("revision", 1) >= 0)
        val defaults = VisualPalette(); val colors = manifest.optJSONObject("colors") ?: JSONObject()
        fun color(key: String, fallback: Int) = runCatching { Color.parseColor(colors.getString(key)) }.getOrDefault(fallback)
        val palette = VisualPalette(color("background", defaults.background), color("surface", defaults.surface),
            color("text", defaults.text), color("secondary", defaults.secondary), color("accent", defaults.accent))
        val missing = mutableSetOf<VisualRole>(); val entries = manifest.optJSONObject("assets") ?: JSONObject()
        var pixels = 0L
        val images = buildMap {
            for (key in entries.keys()) {
                ensureActive()
                val role = VisualRole.fromKey(key) ?: continue
                try {
                    val entry = entries.getJSONObject(key); val path = entry.getString("file")
                    require(path.matches(Regex("[a-zA-Z0-9_./-]+")) && !path.startsWith('/') && ".." !in path.split('/'))
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    open(path).use { BitmapFactory.decodeStream(it, null, options) }
                    require(options.outWidth in 1..32768 && options.outHeight in 1..32768)
                    options.inSampleSize = 1
                    val limit = if (role.monochrome || role.name.startsWith("BRAND")) 512 else 2048
                    while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > limit) options.inSampleSize *= 2
                    val size = options.outWidth.toLong() / options.inSampleSize * (options.outHeight / options.inSampleSize)
                    require(pixels + size <= 16_000_000) { "Theme exceeds decoded pixel budget" }
                    options.inJustDecodeBounds = false
                    val bitmap = requireNotNull(open(path).use { BitmapFactory.decodeStream(it, null, options) })
                    pixels += bitmap.width.toLong() * bitmap.height
                    put(role, VisualBitmap(bitmap, entry.optBoolean("tint", false)))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { missing += role }
            }
        }
        VisualThemePack(manifest.getString("id"), manifest.optLong("revision", 1), palette, VisualAssets(images), missing)
    }
    private fun InputStream.readBytesLimited(max: Int): ByteArray {
        val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(4096)
        while (true) { val n = read(buffer); if (n < 0) break; require(output.size() + n <= max); output.write(buffer, 0, n) }
        return output.toByteArray()
    }
}
