package com.echo.xcast.sender

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.capture.CaptureDisplaySize
import com.echo.xcast.sender.capture.PersistentProjection
import com.echo.xcast.sender.control.HandshakeClient
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ManualEndpoint
import com.echo.xcast.sender.encode.AudioCapture
import com.echo.xcast.sender.encode.AudioCaptureEncoder
import com.echo.xcast.sender.encode.OpusCaptureEncoder
import com.echo.xcast.sender.encode.SenderCodecCapabilities
import com.echo.xcast.sender.encode.VideoEncoder
import com.echo.xcast.sender.session.SenderSessionDefaults
import com.echo.xcast.sender.transport.MirrorMediaSender
import com.echo.xcast.sender.capture.ProjectionHost
import com.echo.xcast.wire.AudioCodec
import com.echo.xcast.wire.AudioConfig
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaSelection
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.adaptive.AdaptiveVideoTier
import com.echo.xcast.wire.adaptive.TierDecision
import com.echo.xcast.wire.adaptive.TierSession
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTiers
import com.echo.xcast.wire.string

import android.app.*
import android.content.Intent
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.os.*
import android.view.Display
import com.echo.xcast.wire.*
import com.echo.xcast.common.displayDeviceModel
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlin.io.encoding.Base64

/** Consent belongs to this foreground session. Activity recreation/background does not own capture. */
class ProjectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var session: Job? = null
    private var client: HandshakeClient? = null
    private var nextStart: Intent? = null
    private var stopping = false
    private var allowInput = false
    private val audioRequested = MutableStateFlow(false)
    private var overlay: AutoCloseable? = null
    override fun onCreate() {
        super.onCreate()
        overlay = ProjectionHost.attachOverlay?.invoke(this, scope)
    }
    internal data class TierTarget(val size: Pair<Int, Int>, val preference: VideoPreference, val decision: TierDecision)
    internal data class CaptureRequest(val size: Pair<Int, Int>, val audio: Boolean, val rebuild: Int,
        val preference: VideoPreference, val tier: TierTarget?)
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) { nextStart = null; stopCasting(); return START_NOT_STICKY }
        if (intent?.action == AUDIO) {
            if (session != null) {
                audioRequested.value = intent.getBooleanExtra(WITH_AUDIO, false) && audioPermitted()
            }
            else stopSelf()
            return START_NOT_STICKY
        }
        if (intent == null) return START_NOT_STICKY
        val consent = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(CONSENT, Intent::class.java)
            else @Suppress("DEPRECATION") (intent.getParcelableExtra(CONSENT) as? Intent)
        val endpoint = runCatching { ManualEndpoint.parse(requireNotNull(intent.getStringExtra(ENDPOINT))) }.getOrNull()
        if (consent == null || endpoint == null) {
            if (session == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (session != null) {
            nextStart = intent
            stopCasting()
            return START_NOT_STICKY
        }
        allowInput = intent.getBooleanExtra("allow_remote_input", false)
        attempt = intent.getStringExtra(ATTEMPT) ?: UUID.randomUUID().toString()
        stage = "foreground_service"
        startedAt = android.os.SystemClock.elapsedRealtime()
        try { startNotification() } catch (failure: RuntimeException) {
            AndroidLogSink.e("XCastSender", "event=start_failed attempt=$attempt stage=$stage", failure)
            state.value = SenderState(false, getString(R.string.xcast_sender_mirror_failed), failed = true)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        audioRequested.value = intent.getBooleanExtra(WITH_AUDIO, SenderSessionDefaults.WITH_AUDIO) && audioPermitted()
        state.value = SenderState(true, getString(R.string.xcast_sender_mirror_preparing), deviceId = intent.getStringExtra(DEVICE_ID))
        session = scope.launch(start = CoroutineStart.LAZY) {
            try { cast(consent, endpoint, intent.getStringExtra(DEVICE_ID)) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // STOP can retire the peer UDP socket before our transport has cancelled.
                // Its final ECONNREFUSED/EOF belongs to the user-requested stop, not a failure.
                if (!stopping) {
                    AndroidLogSink.e("XCastSender", "event=mirror_failed attempt=$attempt stage=$stage elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}", failure)
                    state.value = SenderState(false, getString(R.string.xcast_sender_mirror_failed), failed = true)
                }
            } finally {
                session = null
                stopping = false
                val next = nextStart
                nextStart = null
                if (next != null && scope.isActive) {
                    onStartCommand(next, 0, startId)
                } else {
                    if (state.value.active) state.value = SenderState(false, getString(R.string.xcast_sender_mirror_stopped))
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        session?.start()
        return START_NOT_STICKY
    }

    private var attempt = ""
    @Volatile private var stage = "service"
    private var startedAt = 0L

    private suspend fun cast(consent: Intent, endpoint: ManualEndpoint, expectedId: String?) = coroutineScope {
        stage = "network_selection"
        val lan = requireNotNull(LanConnection.current(getSystemService(ConnectivityManager::class.java)))
        val dimensions = MutableStateFlow(displaySize(this@ProjectionService))
        val rebuild = MutableStateFlow(0)
        val rebuilt = AtomicBoolean()
        val tierTarget = MutableStateFlow<TierTarget?>(null)
        val requests = combine(dimensions, audioRequested, rebuild, tierTarget) { size, audio, rate, tier ->
            CaptureRequest(size, audio, rate, SenderSessionDefaults.videoPreference, tier)
        }.stateIn(this, SharingStarted.Eagerly,
            CaptureRequest(dimensions.value, audioRequested.value, 0, SenderSessionDefaults.videoPreference, null))
        fun requestRebuild(rate: Int) {
            // The transport keeps the failed-response evidence and lowers the tier after one rebuild.
            if (!rebuilt.compareAndSet(false, true)) return
            AndroidLogSink.w("XCastRate", "Controlled encoder reconfiguration target=$rate")
            rebuild.value = rate
        }
        val owner = session
        fun stopIfCurrent() { if (session === owner) stopCasting() }
        val callback = object : MediaProjection.Callback() {
            override fun onStop() { stopIfCurrent() }
            override fun onCapturedContentResize(width: Int, height: Int) {
                if (width > 0 && height > 0) dimensions.value = width to height
            }
        }
        val displays = getSystemService(DisplayManager::class.java)
        val displayListener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) { if (displayId == Display.DEFAULT_DISPLAY) stopIfCurrent() }
            override fun onDisplayChanged(displayId: Int) {
                if (Build.VERSION.SDK_INT < 34 && displayId == Display.DEFAULT_DISPLAY) dimensions.value = displaySize(this@ProjectionService)
            }
        }
        // DisplayManager can notify before getRealSize reflects the new orientation.
        // The committed configuration is a second, authoritative resize input on pre-34 devices.
        val configurationListener = object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                if (Build.VERSION.SDK_INT < 34) {
                    val size = displaySize(this@ProjectionService, newConfig.orientation)
                    if (dimensions.value != size) AndroidLogSink.i("XCastSender", "capture_resize source=configuration size=${size.first}x${size.second}")
                    dimensions.value = size
                }
            }
            override fun onLowMemory() = Unit
        }
        var virtualDisplay: VirtualDisplay? = null
        var retiredSocket: DatagramSocket? = null
        val input = if (allowInput) ProjectionHost.createInput?.invoke(this@ProjectionService, this)?.let { candidate ->
            try { if (candidate.prepare()) candidate else { candidate.close(); null } }
            catch (cancelled: CancellationException) { candidate.close(); throw cancelled }
            catch (_: Exception) { candidate.close(); null }
        } else null
        val active = HandshakeClient(input); client = active
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        val senderId = prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("id", it).apply() }
        val originUs = System.nanoTime() / 1000
        var generation = 0
        stage = "projection"
        val projection = checkNotNull(getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, consent))
        var watchingDisplay = false
        var watchingConfiguration = false
        try {
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            registerComponentCallbacks(configurationListener)
            watchingConfiguration = true
            displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            watchingDisplay = true
            val offered = withContext(Dispatchers.IO) { SenderCodecCapabilities.query(dimensions.value) }
            stage = "handshake"
            active.connect(lan, endpoint, expectedId, senderId, displayDeviceModel(Build.MODEL).take(128), offered) { receiver, local ->
                stage = "capability_negotiation"
                check(!receiver.busy) { getString(R.string.xcast_sender_receiver_busy) }
                check(receiver.videoMirror) { "Receiver cannot accept mirroring" }
                if ("trackUpdates" in receiver.features && "realtimeV2" in receiver.features) {
                    PersistentProjection(this@ProjectionService, projection, lan, endpoint, active, receiver, local, originUs,
                        requests, ::requestRebuild, { tierTarget.value = it }, { audioRequested.value = false }, ::updateSharing, ::firstPresentation, { stage = it }).run()
                    return@connect
                }
                var ladderKey: Pair<Pair<Int, Int>, VideoPreference>? = null
                var ladder = emptyList<MediaSelection>()
                var adaptation: AdaptiveVideoTier? = null
                val tierSession = TierSession()
                // Conflate resize requests, but finish an in-flight CONFIG before the next one.
                // Cancelling a request alone would leave a valid late READY without its reader.
                requests.collect { request ->
                    val (width, height) = request.size
                    val extended = "performanceTiers" in receiver.features
                    val key = request.size to request.preference
                    if (key != ladderKey) {
                        val previousSpec = if (ladderKey?.second == request.preference) ladder.getOrNull(adaptation?.index ?: 0)?.tier else null
                        ladder = VideoTiers.ladder(local, checkNotNull(receiver.media), width, height,
                            if (extended) request.preference else VideoPreference.BALANCED)
                        check(ladder.isNotEmpty()) { "No compatible video tier" }
                        adaptation = AdaptiveVideoTier(ladder, System.nanoTime() / 1000, tierSession, previousSpec)
                        ladderKey = key
                        AndroidLogSink.i("XCastRate", "availableTiers=" + ladder.joinToString { "${it.tier}:${it.encoder.width}x${it.encoder.height}@${it.encoder.fps}" })
                    }
                    val target = request.tier?.takeIf { it.size == request.size && it.preference == request.preference &&
                        it.decision == adaptation?.pending }?.decision
                    val selected = ladder[(target?.index ?: adaptation?.index ?: 0).coerceIn(ladder.indices)]
                    val useOpus = "realtimeV2" in receiver.features && local.opus && receiver.media?.opus == true
                    val wantAudio = request.audio && receiver.playbackAudio && (useOpus || local.aacLc && receiver.media?.aacLc == true)
                    state.update { it.copy(message = getString(R.string.xcast_sender_mirror_preparing)) }
                    withContext(Dispatchers.IO) {
                        val minimum = maxOf(selected.encoder.minBitrate, selected.decoder.minBitrate)
                        val maximum = minOf(selected.encoder.maxBitrate, selected.decoder.maxBitrate)
                        val bitrate = (target?.bitrate ?: request.rebuild.takeIf { it > 0 } ?: selected.bitrate).coerceIn(minimum, maximum)
                        stage = "video_encoder"
                        val encoder = VideoEncoder(selected.encoder, bitrate, ::requestRebuild)
                        val socket = DatagramSocket(null)
                        var sender: MirrorMediaSender? = null
                        var drain: Job? = null
                        var sound: AudioCapture? = null
                        var audioJob: Job? = null
                        var reconfiguring = false
                        try {
                            val remote = InetAddress.getByName(endpoint.address)
                            lan.bindSocket(socket, remote)
                            val mode = selected.encoder
                            if (virtualDisplay == null) virtualDisplay = projection.createVirtualDisplay("XCast", mode.width, mode.height,
                                resources.configuration.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, encoder.surface, null, null)
                            else requireNotNull(virtualDisplay).apply {
                                resize(mode.width, mode.height, resources.configuration.densityDpi); surface = encoder.surface
                            }
                            coroutineScope {
                                drain = launch { encoder.drain() }
                                var asc: ByteArray? = null
                                if (wantAudio) {
                                    val capture: AudioCapture = if (useOpus) OpusCaptureEncoder(projection) else AudioCaptureEncoder(projection)
                                    sound = capture
                                    audioJob = launch {
                                        try { capture.run() }
                                        catch (cancelled: CancellationException) { throw cancelled }
                                        catch (failure: Exception) {
                                            AndroidLogSink.w("XCastSenderAudio", "Audio unavailable; continue silent mirroring", failure)
                                            audioRequested.value = false
                                        }
                                    }
                                    asc = try { withTimeout(8_000) { capture.parameters.await() } }
                                    catch (timeout: TimeoutCancellationException) { null }
                                    catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { null }
                                    if (asc == null) { audioJob?.cancelAndJoin(); audioRequested.value = false }
                                }
                                val (sps, pps) = withTimeout(8_000) { encoder.parameters.await() }
                                val videoSsrc = randomSsrc()
                                var audioSsrc = randomSsrc()
                                while (audioSsrc == videoSsrc) audioSsrc = randomSsrc()
                                val config = MediaConfig(++generation, socket.localPort, VideoConfig(mode.width, mode.height, mode.fps,
                                    bitrate, videoSsrc, randomSsrc(), Base64.encode(sps), Base64.encode(pps), mode.profile, mode.level, mode.mime, encoder.vps?.let { Base64.encode(it) }),
                                    asc?.let { AudioConfig(audioSsrc, randomSsrc(), Base64.encode(it), if (useOpus) AudioCodec.OPUS else AudioCodec.AAC) },
                                    adaptiveBitrate = "adaptiveBitrate" in receiver.features, performanceTiers = extended,
                                    realtimeV2 = "realtimeV2" in receiver.features, extendedVideo = "extendedVideo" in receiver.features)
                                try { input?.invalidateGeometry() }
                                catch (_: Exception) { input?.close() }
                                stage = "configure_transport"
                                val ready = active.configure(config)
                                target?.let { adaptation?.applied(it, System.nanoTime() / 1000) }
                                // READY confirms that the TV retired the previous generation.
                                retiredSocket?.close(); retiredSocket = null
                                socket.connect(InetSocketAddress(endpoint.address, ready.udpPort))
                                val transport = MirrorMediaSender(socket, ready, originUs, sps, pps, encoder::requestIdr,
                                    minimum, maximum, encoder::setBitrate, ::requestRebuild, observeLoad = { load ->
                                    if (extended) adaptation?.observe(load)?.let { decision ->
                                        AndroidLogSink.i("XCastRate", "tier=${ladder[decision.index].tier} index=${decision.index} reason=${decision.reason} bitrate=${decision.bitrate}")
                                        tierTarget.value = TierTarget(request.size, request.preference, decision)
                                    }
                                    adaptation?.ratePolicy.takeIf { extended }
                                }, traceDirectory = cacheDir, onFirstPresentation = ::firstPresentation)
                                sender = transport
                                active.start()
                                try { input?.updateGeometry(config, request.size.first, request.size.second) }
                                catch (_: Exception) { input?.close() }
                                encoder.output = transport::offer
                                sound?.output = if (config.audio != null) transport::offerAudio else null
                                encoder.requestIdr()
                                updateSharing(SenderState(true, getString(if (config.audio != null) R.string.xcast_sender_mirroring_audio else R.string.xcast_sender_mirroring,
                                    mode.width, mode.height), config.audio != null))
                                AndroidLogSink.i("XCastSender", "STARTED session=${receiver.sessionId} generation=$generation ssrc=${config.video.ssrc} ${mode.width}x${mode.height} fps=${mode.fps} level=${mode.level}")
                                val sending = launch { transport.run() }
                                try { requests.first { it != request }; reconfiguring = true }
                                finally {
                                    sending.cancel()
                                    if (reconfiguring) transport.retire() else transport.close()
                                    sending.join()
                                    sound?.output = null; audioJob?.cancelAndJoin()
                                    drain.cancelAndJoin()
                                }
                            }
                        } finally {
                            withContext(NonCancellable) {
                                encoder.output = null
                                sound?.output = null
                                audioJob?.cancelAndJoin()
                                virtualDisplay?.surface = null
                                if (reconfiguring) {
                                    sender?.retire()
                                    retiredSocket?.close(); retiredSocket = socket
                                } else { sender?.close(); socket.close() }
                                drain?.cancelAndJoin(); encoder.close()
                            }
                        }
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                active.close(); client = null
                retiredSocket?.close(); retiredSocket = null
                virtualDisplay?.release()
                if (watchingDisplay) displays.unregisterDisplayListener(displayListener)
                if (watchingConfiguration) unregisterComponentCallbacks(configurationListener)
                try { projection.unregisterCallback(callback) } finally { projection.stop() }
                AndroidLogSink.i("XCastSender", "Projection and encoder released")
            }
        }
    }

    private fun updateSharing(value: SenderState) {
        state.update { value.copy(deviceId = it.deviceId, presented = it.presented, sending = true) }
    }
    private fun firstPresentation() {
        if (!state.value.presented) AndroidLogSink.i("XCastSender", "event=first_presentation attempt=$attempt elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        stage = "streaming"
        state.update { if (it.active) it.copy(presented = true) else it }
    }
    private fun audioPermitted() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun stopCasting() {
        if (stopping) return
        stopping = true
        val ownedSession = session
        val ownedClient = client
        scope.launch {
            try { withContext(Dispatchers.IO) { runCatching { ownedClient?.stop() } } }
            finally { ownedSession?.cancel(); if (ownedSession == null && session == null) stopSelf() }
        }
    }
    private fun startNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.xcast_sender_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL).setSmallIcon(R.drawable.xcast_sender_notification)
            .setContentTitle(getString(R.string.xcast_sender_app_name)).setContentText(getString(R.string.xcast_sender_notification_casting))
            .setContentIntent(open).setOngoing(true).addAction(Notification.Action.Builder(null, getString(R.string.xcast_sender_stop_mirror), stop).build()).build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
    }
    override fun onDestroy() { overlay?.close(); overlay = null; client?.close(); scope.cancel(); super.onDestroy() }
    companion object {
        const val ATTEMPT = "cast_attempt"
        const val CONSENT = "consent"
        const val ENDPOINT = "endpoint"
        const val DEVICE_ID = "deviceId"
        const val STOP = "com.echo.xcast.sender.STOP"
        const val AUDIO = "com.echo.xcast.sender.AUDIO"
        const val WITH_AUDIO = "withAudio"
        private const val CHANNEL = "projection"
        val state = MutableStateFlow(SenderState())
        private fun randomSsrc(): Long { var result: Long; do { result = SecureRandom().nextInt().toLong() and 0xffff_ffffL } while (result == 0L); return result }
        @Suppress("DEPRECATION")
        fun displaySize(context: android.content.Context, orientation: Int = context.resources.configuration.orientation): Pair<Int, Int> {
            val point = Point()
            context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(point)
            return CaptureDisplaySize.oriented(point.x, point.y, when (orientation) {
                Configuration.ORIENTATION_LANDSCAPE -> true
                Configuration.ORIENTATION_PORTRAIT -> false
                else -> null
            })
        }
    }
}

data class SenderState(val active: Boolean = false, val message: String = "", val audio: Boolean = false,
    val deviceId: String? = null, val presented: Boolean = false, val sending: Boolean = false, val failed: Boolean = false)
