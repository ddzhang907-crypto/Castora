package com.echo.xcast.sender

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Button
import android.widget.GridView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.api.*
import com.echo.xcast.sender.media.AndroidMediaCatalog
import com.echo.xcast.sender.ui.SenderScreen
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PhotoLibraryDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test fun nativePickerUsesImagesOnly() {
        val contract = ActivityResultContracts.PickMultipleVisualMedia()
        val intent = contract.createIntent(context, PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            .putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        assertEquals("image/*", intent.type)
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
    }

    @Test fun catalogReadsCaptureTimeAndImageThumbnailAndRejectsVideo() = runBlocking {
        val resolver = context.contentResolver
        val owned = mutableListOf<android.net.Uri>()
        try {
            val date = 1_700_000_000_000L
            val image = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "xcast-photo-regression-${System.nanoTime()}.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.ImageColumns.DATE_TAKEN, date)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })).also { owned += it }
            val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff459bc1.toInt()) }
            try { resolver.openOutputStream(image)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) } }
            finally { bitmap.recycle() }
            resolver.openFileDescriptor(image, "rw")!!.use { descriptor ->
                android.media.ExifInterface(descriptor.fileDescriptor).apply {
                    setAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL, "2023:11:14 22:13:20")
                    setAttribute(android.media.ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+00:00")
                    saveAttributes()
                }
            }
            resolver.update(image, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            val catalog = AndroidMediaCatalog(context)
            val entry = catalog.inspect(image.toString(), MediaKind.PHOTO)
            assertEquals(date, entry.timestampMs)
            assertTrue(requireNotNull(catalog.thumbnail(entry)).isNotEmpty())

            val video = requireNotNull(resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "xcast-photo-regression-${System.nanoTime()}.mp4")
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })).also { owned += it }
            try { catalog.inspect(video.toString(), MediaKind.PHOTO); fail("Video must not enter photo selection") }
            catch (_: IllegalArgumentException) { }
        } finally { owned.forEach { resolver.delete(it, null, null) } }
    }

    @Test fun photosKeepChronologyAndSelectionAcrossCancelReloadAndRestore() {
        val old = MediaEntry("content://test/old", "旧照片", "image/jpeg", MediaKind.PHOTO, timestampMs = 100)
        val recent = old.copy(uri = "content://test/recent", title = "新照片", timestampMs = 200)
        val unknown = old.copy(uri = "content://test/unknown", title = "无时间照片", timestampMs = 0)
        val entries = listOf(old, unknown, recent)
        val catalog = object : MediaCatalog {
            override suspend fun list(kind: MediaKind, offset: Int, limit: Int): List<MediaEntry> =
                error("Photo selection must not enumerate the whole media library")
            override suspend fun inspect(uri: String, kind: MediaKind) = entries.single { it.uri == uri }
            override suspend fun thumbnail(item: MediaEntry): ByteArray? = null
        }
        run {
            lateinit var screen: SenderScreen
            var pickerLaunches = 0
            var castQueue = emptyList<MediaEntry>()
            val saved = Bundle()
            fun visible() = screen.findViewById<GridView>(com.echo.xcast.sender.ui.R.id.list).adapter.let { adapter ->
                (0 until adapter.count).map { adapter.getItem(it) as MediaEntry }
            }
            instrumentation.runOnMainSync {
                val themed = androidx.appcompat.view.ContextThemeWrapper(context, androidx.appcompat.R.style.Theme_AppCompat)
                val controller = (context.applicationContext as SenderApplication).mediaRuntime.controller
                screen = SenderScreen(themed, controller, catalog)
                screen.requestLibrary = { screen.reloadLibrary() }
                screen.pickPhotos = { pickerLaunches++ }
                screen.cast = { castQueue = it }
                screen.findViewById<Button>(com.echo.xcast.sender.ui.R.id.photo).performClick()
                assertEquals(1, pickerLaunches)
                screen.imported(entries + old)
                assertEquals(listOf(recent, old, unknown), visible())
                screen.imported(emptyList())
                screen.reloadLibrary()
                screen.findViewById<Button>(com.echo.xcast.sender.ui.R.id.selected).performClick()
                assertEquals(listOf(recent, old, unknown), castQueue)
                screen.saveUiState(saved)
                screen = SenderScreen(themed, controller, catalog)
                screen.requestLibrary = { screen.reloadLibrary() }
                screen.pickPhotos = { pickerLaunches++ }
                screen.restoreUiState(saved)
            }
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertEquals(1, pickerLaunches)
                assertEquals(listOf(recent, old, unknown), visible())
                screen.home()
                screen.findViewById<Button>(com.echo.xcast.sender.ui.R.id.photo).performClick()
                assertEquals(2, pickerLaunches)
                assertEquals(listOf(recent, old, unknown), visible())
            }
        }
    }
}
