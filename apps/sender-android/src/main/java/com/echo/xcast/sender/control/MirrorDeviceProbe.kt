package com.echo.xcast.sender.control

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ManualEndpoint
import com.echo.xcast.sender.encode.SenderCodecCapabilities
import com.echo.xcast.sender.session.SenderSessionDefaults

import android.os.Build
import com.echo.xcast.common.displayDeviceModel
import com.echo.xcast.sender.api.SenderDevice
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTiers
import kotlinx.coroutines.*

internal class ReceiverCapacityExceeded : IllegalStateException("Receiver capacity reached")

/** Short HELLO/CAPS check on selection; capture still negotiates its own session. */
internal suspend fun probeMirrorDevice(lan: LanConnection, device: SenderDevice, senderId: String,
    displaySize: Pair<Int, Int>) = coroutineScope {
    val client = HandshakeClient()
    val ready = CompletableDeferred<Unit>()
    val connection = launch {
        try {
            val offered = withContext(Dispatchers.IO) { SenderCodecCapabilities.query(displaySize) }
            client.connect(lan, ManualEndpoint(device.address, requireNotNull(device.mirrorPort)), device.id,
                senderId, displayDeviceModel(Build.MODEL).take(128), offered) { hello, media ->
                val selected = hello.media?.let { VideoTiers.ladder(media, it, displaySize.first, displaySize.second,
                    if ("performanceTiers" in hello.features) SenderSessionDefaults.videoPreference else VideoPreference.BALANCED).firstOrNull() }
                if (hello.busy) throw ReceiverCapacityExceeded()
                check(hello.videoMirror && selected != null) { "Receiver cannot accept mirroring" }
                AndroidLogSink.i("XCastSender", "Device selected HELLO/CAPS; features=${hello.features}; selection=$selected")
                ready.complete(Unit)
            }
            if (!ready.isCompleted) ready.completeExceptionally(IllegalStateException("Receiver disconnected"))
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { ready.completeExceptionally(failure) }
    }
    try { withTimeout(10_000) { ready.await() } }
    finally { client.close(); connection.cancelAndJoin() }
}
