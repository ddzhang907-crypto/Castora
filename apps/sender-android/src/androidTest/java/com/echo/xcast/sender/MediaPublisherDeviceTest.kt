package com.echo.xcast.sender

import android.content.ContentValues
import android.graphics.Bitmap
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.api.*
import com.echo.xcast.sender.media.*
import com.echo.xcast.sender.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.net.*

class MediaPublisherDeviceTest {
    @Test fun leaseSupportsHeadRangesAndRevokesAfterClose() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val resolver = app.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "XCast HTTP fixture.png")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        })!!
        val bitmap = Bitmap.createBitmap(32, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff9ddcff.toInt()) }
        resolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }; bitmap.recycle()
        val publisher = HttpMediaPublisher(app, AndroidMediaCatalog(app)) { InetAddress.getByName("127.0.0.1") }
        val lease = publisher.publish(MediaEntry(uri.toString(), "HTTP fixture", "image/png", MediaKind.PHOTO),
            SenderDevice("loopback", "test", "127.0.0.1"))
        fun request(method: String = "GET", range: String? = null): Triple<Int, ByteArray, Long> {
            val uri = URI(lease.url)
            return Socket().use { connection ->
                connection.connect(InetSocketAddress(uri.host, uri.port), 2000); connection.soTimeout = 2000
                connection.getOutputStream().write(("$method ${uri.path} HTTP/1.1\r\nHost: ${uri.host}\r\n" +
                    (range?.let { "Range: $it\r\n" } ?: "") + "\r\n").toByteArray())
                val input = connection.getInputStream().buffered()
                fun line(): String = buildString { while (true) { val c = input.read(); if (c < 0 || c == 10) break; if (c != 13) append(c.toChar()) } }
                val code = line().split(' ')[1].toInt(); var length = 0L
                while (true) { val line = line(); if (line.isEmpty()) break
                    if (line.startsWith("Content-Length:", true)) length = line.substringAfter(':').trim().toLong() }
                Triple(code, input.readBytes(), length)
            }
        }
        try {
            val full = request(); assertEquals(200, full.first); assertTrue(full.second.isNotEmpty())
            val head = request("HEAD"); assertEquals(200, head.first); assertEquals(full.second.size.toLong(), head.third); assertEquals(0, head.second.size)
            val partial = request(range = "bytes=5-14"); assertEquals(206, partial.first)
            assertArrayEquals(full.second.sliceArray(5..14), partial.second)
            val suffix = request(range = "bytes=-8"); assertArrayEquals(full.second.takeLast(8).toByteArray(), suffix.second)
            assertEquals(416, request(range = "bytes=999999-").first)
            lease.close()
            assertTrue(runCatching { request() }.isFailure)
        } finally { lease.close(); resolver.delete(uri, null, null) }
    }
    @Test fun missingThemeImageUsesPaletteFallback() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val palette = SenderThemeSpec(accent = 0xffffd28c.toInt())
        val result = SenderThemeAssets.load(app, android.net.Uri.parse("content://com.echo.xcast.missing/background"), palette)
        assertNull(result.backgroundImage); assertEquals(palette.accent, result.accent)
    }
}
