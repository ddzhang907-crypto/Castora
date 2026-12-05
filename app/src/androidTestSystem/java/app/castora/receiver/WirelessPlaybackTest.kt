package app.castora.receiver

import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage as ActivityStage
import app.castora.core.CastProtocol
import app.castora.core.Receiver
import com.echo.xcast.common.LogSink
import com.echo.xcast.miracast.IpMiracastReceiver
import com.echo.xcast.miracast.source.RecordedTs
import com.echo.xcast.miracast.source.RecordedTsProducer
import com.echo.xcast.miracast.source.SourceSession
import com.echo.xcast.miracast.source.Stage
import com.echo.xcast.miracast.wire.ResolvedLink
import com.echo.xcast.realtime.ContainerPlaybackFactory
import com.echo.xcast.render.AndroidAudioFocusDriver
import com.echo.xcast.render.RenderAudioFocus
import com.echo.xcast.ui.api.SessionSurface
import java.net.InetAddress
import java.net.ServerSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertTrue
import org.junit.Test

/** Exercises the production IP, RTP, TS, Castora session and Android rendering path without a WFD radio. */
class WirelessPlaybackTest {
    @Test fun realSocketsProduceHardwareVideoAndAudioOnTheReceiver() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val fixture = context.cacheDir.resolve("wfd-test.ts")
        instrumentation.context.assets.open("mirror.ts").use { src -> fixture.outputStream().use(src::copyTo) }
        val recording = RecordedTs.inspect(fixture)
        val end = recording.entries.last().atUs.coerceAtLeast(1)
        val replay = recording.copy(entries = recording.entries.map { it.copy(atUs = it.atUs * 6_000_000 / end) })
        val ip = InetAddress.getByName("127.0.0.1")
        val port = ServerSocket(0).use { it.localPort }
        val source = SourceSession(recording.config(), { RecordedTsProducer(replay) }, { _, _ -> })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val hardware = CompletableDeferred<Unit>()
        val displayed = CompletableDeferred<Unit>()
        val audio = CompletableDeferred<Unit>()
        val log = LogSink { tag, message, error ->
            android.util.Log.d(tag, message, error)
            if ("hardware=true" in message) hardware.complete(Unit)
            if ("event=first_output" in message) displayed.complete(Unit)
            if ("backend=Oboe" in message) audio.complete(Unit)
        }
        val wire = IpMiracastReceiver(ip, ip, port, log = log)
        val player = ContainerPlaybackFactory(wire.containers, scope, log, RenderAudioFocus(AndroidAudioFocusDriver(context)))
        val adapter = MirrorAdapter(CastProtocol.Miracast, wire, player, player)
        val receiver = Receiver(listOf(adapter))
        var surface: SessionSurface? = null
        val launch = "am start -W -n ${context.packageName}/${MainActivity::class.java.name}"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(launch)).use { it.readBytes() }
        val activity = withContext(Dispatchers.Main) {
            ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(ActivityStage.RESUMED).filterIsInstance<MainActivity>().single()
        }
        try {
            scope.launch { receiver.state.collect { adapter.audioOwner(it.mainAudio) } }
            val sender = async(Dispatchers.IO) { source.run(ResolvedLink(ip, ip, port)) }
            withTimeout(25_000) {
                source.state.first { it.stage == Stage.LISTENING }
                assertTrue(receiver.start())
                val tile = adapter.tiles.first { it.isNotEmpty() }.single()
                withContext(Dispatchers.Main) {
                    surface = tile.surfaces.create(activity, scope).also { target ->
                        activity.addContentView(target.view, ViewGroup.LayoutParams(-1, -1))
                        target.bind(tile.renderId)
                    }
                }
                hardware.await()
                displayed.await()
                audio.await()
                if (InstrumentationRegistry.getArguments().getString("capture") == "true") {
                    val bitmap = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    try {
                        context.cacheDir.resolve("miracast-frame.png").outputStream().use {
                            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
                        }
                    } finally { bitmap.recycle() }
                }
                sender.await()
                receiver.state.first { it.sessions.isEmpty() }
            }
        } finally {
            source.stop()
            receiver.stop()
            withContext(Dispatchers.Main) { surface?.close(); activity.finish() }
            scope.cancel()
            fixture.delete()
        }
    }
}
