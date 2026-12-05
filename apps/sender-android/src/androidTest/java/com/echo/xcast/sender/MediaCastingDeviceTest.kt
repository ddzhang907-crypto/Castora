package com.echo.xcast.sender

import android.content.ContentValues
import android.content.Intent
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Opt-in LAN smoke test. Fixtures live in the app's external files/smoke directory. */
class MediaCastingDeviceTest {
    @Test fun localVideoMusicAndPhotosReachTheSelectedTelevision() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val address = InstrumentationRegistry.getArguments().getString("receiver")
        assumeTrue("Pass -e receiver <TV IPv4> to run this device test", !address.isNullOrBlank())
        val app = instrumentation.targetContext.applicationContext as SenderApplication
        val activity = android.content.ComponentName(app, SenderActivity::class.java).flattenToString()
        val runtime = app.mediaRuntime
        val resolver = app.contentResolver
        val owned = mutableListOf<android.net.Uri>()
        fun import(name: String, mime: String, kind: MediaKind): MediaEntry {
            val collection = when (kind) {
                MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                MediaKind.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                MediaKind.PHOTO -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            }
            val uri = requireNotNull(resolver.insert(collection, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "XCast smoke $name")
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }))
            owned += uri
            // The fixtures were pushed by adb; read with that same shell identity before
            // inserting app-owned MediaStore rows (some OEMs deny shell-created file owners).
            val fixture = instrumentation.uiAutomation.executeShellCommand(
                "cat /sdcard/Android/data/${app.packageName}/files/smoke/$name")
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fixture).use { input ->
                resolver.openOutputStream(uri)!!.use { input.copyTo(it) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return MediaEntry(uri.toString(), "XCast smoke $name", mime, kind)
        }
        suspend fun waitFor(label: String, predicate: (SenderSnapshot) -> Boolean) {
            val reached = withTimeoutOrNull(25_000) { while (!predicate(runtime.controller.state.value)) delay(100); true } == true
            assertTrue("$label: ${runtime.controller.state.value}", reached)
        }
        suspend fun captureControls(name: String) {
            delay(700)
            val root = instrumentation.uiAutomation.rootInActiveWindow
            val mini = root?.findAccessibilityNodeInfosByViewId("${app.packageName}:id/mini")?.firstOrNull()
            assertNotNull("The running cast must have a mini controller", mini)
            mini!!.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
            delay(500)
            val image = instrumentation.uiAutomation.takeScreenshot()
            assertNotNull(image)
            val directory = File(app.getExternalFilesDir(null), "sender-screenshots").apply { mkdirs() }
            File(directory, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            image.recycle()
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        }
        suspend fun play(device: SenderDevice, queue: List<MediaEntry>) {
            withContext(Dispatchers.Main) {
                runtime.pending = { runtime.controller.start(device, queue) }
                app.startForegroundService(Intent(app, MediaCastService::class.java))
            }
            waitFor("start ${queue.first().kind}") { it.item?.uri == queue.first().uri && it.phase in setOf(CastPhase.PLAYING, CastPhase.FAILED) }
            assertEquals(runtime.controller.state.value.message, CastPhase.PLAYING, runtime.controller.state.value.phase)
        }
        try {
            instrumentation.uiAutomation.executeShellCommand("am start -W -n $activity").use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
            }
            delay(1_000)
            val device = withTimeout(15_000) {
                var found: SenderDevice? = null
                while (found == null) found = runtime.dlna.discover().firstOrNull { it.address == address }
                found
            }
            val video = import("video.mp4", "video/mp4", MediaKind.VIDEO)
            val music = import("music.mp3", "audio/mpeg", MediaKind.MUSIC)
            val photo = import("photo.jpg", "image/jpeg", MediaKind.PHOTO)
            play(device, listOf(video))
            captureControls("video-controls")
            val generation = runtime.controller.state.value.generation
            assertTrue(runtime.controller.state.value.remote!!.canPause)
            runtime.controller.playPause(generation)
            waitFor("pause video") { it.phase == CastPhase.PAUSED }
            waitFor("video seek available") { it.remote?.canSeek == true }
            runtime.controller.seek(generation, 15_000)
            runtime.controller.playPause(generation)
            waitFor("seek and resume video") { it.phase == CastPhase.PLAYING && (it.remote?.positionMs ?: 0) >= 14_000 }
            // Background supply continues without the Activity or discovery lock.
            instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            delay(4_000)
            assertEquals(CastPhase.PLAYING, runtime.controller.state.value.phase)
            instrumentation.uiAutomation.executeShellCommand("am start -W -n $activity").use {
                android.os.ParcelFileDescriptor.AutoCloseInputStream(it).bufferedReader().readText()
            }
            play(device, listOf(music, music))
            captureControls("music-controls")
            runtime.controller.seek(runtime.controller.state.value.generation, 1_000)
            delay(2_000)
            assertEquals(0, runtime.controller.state.value.index)
            play(device, listOf(photo, photo.copy(title = "Second photo")))
            captureControls("photo-controls")
            val first = runtime.controller.state.value.generation
            assertFalse(runtime.controller.state.value.slideshow)
            delay(2_000)
            assertEquals(first, runtime.controller.state.value.generation)
            runtime.controller.slideshow(first, true, 3, false)
            waitFor("next photo") { it.index == 1 && it.phase == CastPhase.PLAYING }
            delay(3_500)
            assertFalse(runtime.controller.state.value.slideshow)
        } finally {
            runtime.controller.stop(runtime.controller.state.value.generation)
            owned.forEach { resolver.delete(it, null, null) }
        }
    }
}
