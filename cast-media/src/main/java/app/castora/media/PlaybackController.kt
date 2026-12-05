package app.castora.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Network
import android.view.SurfaceView
import android.view.SurfaceHolder
import java.nio.ByteBuffer
import androidx.media3.common.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import app.castora.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.*
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max

enum class MediaFailure { Network, Format, Source, Playback }
private class ImageFailure(val reason: MediaFailure) : IOException()
data class Presentation(val id: SessionId, val media: UrlMedia, val image: Bitmap? = null,
                        val aspect: Float = 16f/9, val firstFrame: Boolean = false, val failure: MediaFailure? = null,
                        val artwork: Bitmap? = null)

/** Android main thread owns the player and surface binding. A window can detach without ending its lease. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlaybackController(context: Context) {
    private val app = context.applicationContext
    private val current = MutableStateFlow<Presentation?>(null)
    val presentation = current.asStateFlow()
    private val time = MutableStateFlow(MediaClock())
    val clock = time.asStateFlow()
    private var exo: ExoPlayer? = null
    private var platform: PlatformVideo? = null
    private var surface: SurfaceView? = null
    private var work: CoroutineScope? = null
    private var client: OkHttpClient? = null
    private var imageTask: Job? = null
    private var artworkTask: Job? = null
    private var imageReady = false
    private var wantsPlay = false
    private var volume = 100
    private var muted = false
    private var audioOwner: SessionId? = null
    private var liveGain = 1f

    fun selectAudio(owner: SessionId?) {
        audioOwner = owner
        exo?.volume = gain()
        platform?.setGain(gain())
        liveDecoder?.gain = if (current.value?.id == owner) liveGain else 0f
    }
    private var liveDecoder: LiveDecoder? = null
    private val surfaceChanges = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) { liveDecoder?.surface = holder.surface }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { liveDecoder?.surface = holder.surface }
        override fun surfaceDestroyed(holder: SurfaceHolder) { liveDecoder?.surface = null }
    }

    val live = LivePlayback { id, kind -> withContext(Dispatchers.Main.immediate) {
        if (current.value != null) return@withContext null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        work = scope
        current.value = Presentation(id, UrlMedia("", "", "", "", kind))
        time.value = MediaClock(MediaPhase.Buffering)
        val decoder = LiveDecoder(kind == ContentKind.Mirroring, { w, h -> scope.launch {
            if (current.value?.id == id) {
                // Keep the decoder buffer at the source size as Compose resizes its on-screen view.
                surface?.holder?.setFixedSize(w, h)
                current.update { it?.copy(firstFrame = true, aspect = w.toFloat() / maxOf(h,1)) }
                time.update { it.copy(phase = MediaPhase.Playing) }
            }
        } }, { scope.launch {
            if (current.value?.id == id && kind == ContentKind.Audio) time.update { it.copy(phase = MediaPhase.Playing) }
        } }, { scope.launch {
            if (current.value?.id == id) {
                current.update { it?.copy(failure = MediaFailure.Format) }
                time.update { it.copy(phase = MediaPhase.Error) }
            }
        } })
        liveGain = 1f
        liveDecoder = decoder
        selectAudio(audioOwner)
        decoder.surface = surface?.holder?.surface
        object : LiveOutput {
            override val clock = this@PlaybackController.clock
            private var clockJob: Job? = null
            private var coverJob: Job? = null
            override fun offer(format: LiveFormat, bytes: ByteBuffer, timestampUs: Long, sampleRate: Int, channels: Int) =
                decoder.offer(format, bytes, timestampUs, sampleRate, channels)
            override fun flush() {
                decoder.flush()
                scope.launch { if (kind == ContentKind.Audio && current.value?.id == id) time.update { it.copy(phase = MediaPhase.Paused) } }
            }
            override fun volume(gain: Float) { scope.launch {
                if (current.value?.id == id) { liveGain = gain.coerceIn(0f, 1f); selectAudio(audioOwner) }
            } }
            override fun metadata(title: String?, artist: String?, artwork: ByteArray?) {
                scope.launch {
                    if (current.value?.id != id) return@launch
                    current.update { it?.copy(media = it.media.copy(title = title ?: it.media.title, artist = artist ?: it.media.artist)) }
                    if (artwork != null) {
                        coverJob?.cancel()
                        if (artwork.isEmpty()) { current.update { it?.copy(artwork = null) }; return@launch }
                        coverJob = scope.launch {
                            val bitmap = withContext(Dispatchers.Default) {
                                val o=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                                BitmapFactory.decodeByteArray(artwork,0,artwork.size,o)
                                if (o.outWidth !in 1..8192 || o.outHeight !in 1..8192) return@withContext null
                                o.inJustDecodeBounds=false
                                while(maxOf(o.outWidth,o.outHeight)/o.inSampleSize.coerceAtLeast(1)>512) o.inSampleSize=o.inSampleSize.coerceAtLeast(1)*2
                                BitmapFactory.decodeByteArray(artwork,0,artwork.size,o)
                            }
                            current.update { if(it?.id==id) it.copy(artwork=bitmap) else it }
                        }
                    }
                }
            }
            override fun progress(positionMs: Long, durationMs: Long, seekable: Boolean) {
                scope.launch {
                    if (positionMs < 0) {
                        time.update { it.copy(seekable = seekable) }
                        return@launch
                    }
                    clockJob?.cancel()
                    val base=decoder.playedMs.get()
                    time.update { it.copy(seekable=seekable) }
                    clockJob=scope.launch {
                        while (current.value?.id==id) {
                            val value=positionMs+(decoder.playedMs.get()-base).coerceAtLeast(0)
                            time.update { it.copy(positionMs=if(durationMs>=0) value.coerceAtMost(durationMs) else value,
                                durationMs=durationMs) }
                            delay(400)
                        }
                    }
                }
            }
            override suspend fun close() {
                withContext(Dispatchers.Main.immediate) { if(current.value?.id==id) release() }
                withContext(Dispatchers.IO) { decoder.awaitClosed() }
            }
        }
    } }

    fun bind(network: Network?, local: Inet4Address, prefix: Int): UrlPlayback {
        val policy = MediaNetwork(local, prefix)
        return object : UrlPlayback {
            override val activeId get() = current.value?.id
            override val clock = this@PlaybackController.clock
            override fun accepts(uri: String) = policy.valid(uri)
            override suspend fun open(id: SessionId, media: UrlMedia) = withContext(Dispatchers.Main.immediate) {
                val fromSender = media.resources != null && SenderResources.handles(media.uri)
                if ((!fromSender && !policy.valid(media.uri)) || current.value != null) return@withContext false
                val http = policy.client(network)
                client = http
                current.value = Presentation(id, media)
                time.value = MediaClock(MediaPhase.Buffering, volume = volume, muted = muted)
                work = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
                try {
                    if (media.kind == ContentKind.Image) loadImage(id, http, media.uri) else preparePlayer(id, http, media)
                } catch (e: IllegalStateException) {
                    current.update { it?.copy(failure = MediaFailure.Playback) }
                    time.value = time.value.copy(phase = MediaPhase.Error)
                    release()
                    return@withContext false
                }
                true
            }
            override suspend fun control(id: SessionId, command: SessionCommand, positionMs: Long?) =
                withContext(Dispatchers.Main.immediate) { perform(id, command, positionMs) }
            override suspend fun level(id: SessionId?, volume: Int?, muted: Boolean?) = withContext(Dispatchers.Main.immediate) {
                if (current.value?.id != id) return@withContext false
                volume?.let { this@PlaybackController.volume = it.coerceIn(0,100) }
                muted?.let { this@PlaybackController.muted = it }
                exo?.volume = gain()
                platform?.setGain(gain())
                time.value = time.value.copy(volume = this@PlaybackController.volume, muted = this@PlaybackController.muted)
                true
            }
            override suspend fun close(id: SessionId) = withContext(Dispatchers.Main.immediate) {
                if (current.value?.id == id) release()
            }
        }
    }
    fun attach(view: SurfaceView) {
        surface = view; view.holder.addCallback(surfaceChanges)
        liveDecoder?.surface = view.holder.surface; exo?.setVideoSurfaceView(view)
        platform?.display(view.holder)
    }
    fun detach(view: SurfaceView) {
        view.holder.removeCallback(surfaceChanges)
        if (surface === view) { liveDecoder?.surface = null; exo?.clearVideoSurfaceView(view); platform?.display(null); surface = null }
    }

    private fun release() {
        current.value?.media?.resources?.close()
        if (liveDecoder != null) surface?.holder?.setSizeFromLayout()
        liveDecoder?.close(); liveDecoder = null
        artworkTask = null // The session scope below owns and cancels its decode.
        current.value = null
        work?.cancel(); work = null
        imageTask = null; imageReady = false; wantsPlay = false
        exo?.release(); exo = null
        platform?.close(); platform = null
        client?.dispatcher?.cancelAll(); client?.connectionPool?.evictAll(); client = null
        time.value = MediaClock(volume = volume, muted = muted)
    }
    private fun gain() = if (muted || current.value?.id != audioOwner) 0f else volume / 100f
    private fun preparePlayer(id: SessionId, http: OkHttpClient, media: UrlMedia) {
        val network = OkHttpDataSource.Factory(http).setUserAgent("Castora/1")
        val factory = media.resources?.let { SenderDataSource.factory(it, network) } ?: network
        fun usePlatform(position: Long, play: Boolean, reason: String): Boolean {
            if (media.kind != ContentKind.Video || platform != null || current.value?.id != id) return false
            val wasPaused = time.value.phase == MediaPhase.Paused || (wantsPlay && !play)
            val previous = exo
            exo = null
            previous?.release()
            return try {
                val relay = PlatformMediaRelay(media.uri, media.mime, factory, media.preparePlaylist)
                val fallback = try {
                    PlatformVideo(app, relay, position, play, wasPaused,
                        { current.update { if (it?.id == id) it.copy(firstFrame = true) else it } },
                        { w, h -> current.update { if (it?.id == id) it.copy(aspect = w.toFloat() / h) else it } },
                        { failure ->
                            if (current.value?.id == id) {
                                current.update { it?.copy(failure = failure) }
                                time.update { it.copy(phase = MediaPhase.Error) }
                            }
                        })
                } catch (failure: Exception) { relay.close(); throw failure }
                platform = fallback
                current.update { it?.copy(firstFrame = false) }
                time.update { it.copy(phase = MediaPhase.Buffering) }
                fallback.prepare(surface?.holder, gain())
                android.util.Log.i("CastoraMedia", "Video switched to platform MediaPlayer, Media3 reason=$reason")
                true
            } catch (failure: Exception) {
                platform?.close()
                platform = null
                time.update { it.copy(phase = MediaPhase.Error) }
                false
            }
        }
        work?.launch {
            while (isActive) {
                exo?.let(::sample) ?: platform?.let { time.value = it.sample(time.value) }
                delay(450)
            }
        }
        val item = MediaItem.fromUri(media.uri)
        fun hlsSource() = HlsMediaSource.Factory(factory).apply {
            media.preparePlaylist?.let { setPlaylistParserFactory(SourcePlaylistParser(it)) }
        }.createMediaSource(item)
        val source = if (media.mime.endsWith("mpegurl", true)) hlsSource()
            else ProgressiveMediaSource.Factory(factory).createMediaSource(item)
        val failedDecoder = AtomicReference<String?>()
        val renderers = DefaultRenderersFactory(app).setEnableDecoderFallback(true)
            .setMediaCodecSelector { mime, secure, tunneled ->
                val excluded = failedDecoder.get()
                MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneled).filter { it.name != excluded }
            }
        val player = try { ExoPlayer.Builder(app, renderers).build() } catch (failure: IllegalStateException) {
            if (usePlatform(0, false, "initialization")) return
            throw failure
        }
        var tryUnlabelledPlaylist = media.mime.isBlank()
        exo = player
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.volume = gain()
        surface?.let(player::setVideoSurfaceView)
        player.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(metadata: MediaMetadata) {
                if (media.kind != ContentKind.Audio || current.value?.id != id) return
                artworkTask?.cancel()
                val title =
                    media.title.ifBlank { metadata.title?.toString().orEmpty().take(256) }
                val artist =
                    media.artist.ifBlank { metadata.artist?.toString().orEmpty().take(256) }
                current.update {
                    it?.copy(media = media.copy(title = title, artist = artist), artwork = null)
                }
                val data = metadata.artworkData ?: return
                if (data.size > 2 * 1024 * 1024) return
                artworkTask =
                    work?.launch {
                        val cover =
                            withContext(Dispatchers.Default) {
                                val bounds =
                                    BitmapFactory.Options().apply { inJustDecodeBounds = true }
                                BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                                if (bounds.outWidth !in 1..8192 || bounds.outHeight !in 1..8192)
                                    return@withContext null
                                var sample = 1
                                while (
                                    maxOf(bounds.outWidth, bounds.outHeight) / sample > 512
                                ) sample *= 2
                                BitmapFactory.decodeByteArray(
                                    data,
                                    0,
                                    data.size,
                                    BitmapFactory.Options().apply { inSampleSize = sample },
                                )
                            }
                        current.update { if (it?.id == id) it.copy(artwork = cover) else it }
                    }
            }
            override fun onEvents(player: Player, events: Player.Events) { if (current.value?.id == id && exo === player) sample(player) }
            override fun onPlayerError(error: PlaybackException) {
                if (current.value?.id != id || exo !== player) return
                if (tryUnlabelledPlaylist && error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED) {
                    tryUnlabelledPlaylist = false
                    player.setMediaSource(hlsSource())
                    player.prepare()
                    return
                }
                // A codec can accept configuration, then fail when it sees the first frames.
                val decoder = (error.cause as? MediaCodecDecoderException)?.codecInfo?.name
                if (decoder != null && failedDecoder.compareAndSet(null, decoder)) {
                    player.prepare()
                    return
                }
                if (error.errorCode in 3000..4999 &&
                    usePlatform(player.currentPosition.coerceAtLeast(0), player.playWhenReady, error.errorCode.toString())) return
                val failure = when (error.errorCode) {
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> MediaFailure.Network
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> MediaFailure.Source
                    in 3000..4999 -> MediaFailure.Format
                    else -> MediaFailure.Playback
                }
                current.update { if (it?.id == id) it.copy(failure = failure) else it }
            }
            override fun onRenderedFirstFrame() {
                if (exo === player) current.update { if (it?.id == id) it.copy(firstFrame = true) else it }
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (exo === player && videoSize.width > 0 && videoSize.height > 0)
                    current.update { if (it?.id == id) it.copy(aspect = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height) else it }
            }
        })
        try {
            player.setMediaSource(source)
            player.prepare()
        } catch (failure: IllegalStateException) {
            if (!usePlatform(0, false, "preparation")) throw failure
        }
    }
    private fun sample(player: Player) {
        val phase = when {
            player.playerError != null -> MediaPhase.Error
            player.playbackState == Player.STATE_ENDED -> MediaPhase.Ended
            player.playbackState == Player.STATE_BUFFERING -> MediaPhase.Buffering
            player.isPlaying -> MediaPhase.Playing
            player.playbackState == Player.STATE_READY && (wantsPlay || time.value.phase == MediaPhase.Paused) -> MediaPhase.Paused
            else -> MediaPhase.Stopped
        }
        time.value = MediaClock(phase, player.duration.takeIf { it != C.TIME_UNSET } ?: -1,
            player.currentPosition.coerceAtLeast(0), volume, muted, player.isCurrentMediaItemSeekable)
    }
    private fun perform(id: SessionId, command: SessionCommand, position: Long?): Boolean {
        val item = current.value?.takeIf { it.id == id } ?: return false
        if (item.media.kind == ContentKind.Image) {
            if (command != SessionCommand.Resume) return false
            wantsPlay = true
            if (imageReady) time.value = time.value.copy(phase = MediaPhase.Playing)
            else if (time.value.phase == MediaPhase.Error) loadImage(id, checkNotNull(client), item.media.uri)
            return true
        }
        platform?.let { return it.command(command, position).also { _ -> time.value = it.sample(time.value) } }
        val p = exo ?: return false
        when (command) {
            SessionCommand.Resume -> {
                wantsPlay = true
                if (p.playerError != null) p.prepare()
                if (p.playbackState == Player.STATE_ENDED) p.seekToDefaultPosition()
                p.play()
            }
            SessionCommand.Pause -> {
                p.pause()
                if (p.playbackState == Player.STATE_READY) time.value = time.value.copy(phase = MediaPhase.Paused)
            }
            SessionCommand.Seek -> {
                if (!p.isCurrentMediaItemSeekable || position == null || position < 0) return false
                p.seekTo(position)
            }
        }
        sample(p)
        return true
    }
    private fun loadImage(id: SessionId, http: OkHttpClient, uri: String) {
        imageTask?.cancel()
        time.value = time.value.copy(phase = MediaPhase.Buffering)
        imageTask = work?.launch {
            try {
                val bitmap = readImage(http, uri)
                if (current.value?.id == id) {
                    imageReady = true
                    current.update { it?.copy(image = bitmap, aspect = bitmap.width.toFloat()/bitmap.height) }
                    time.value = time.value.copy(phase = if (wantsPlay) MediaPhase.Playing else MediaPhase.Stopped)
                }
            } catch (e: IOException) {
                if (current.value?.id == id) {
                    current.update { it?.copy(failure = (e as? ImageFailure)?.reason ?: MediaFailure.Network) }
                    time.value = time.value.copy(phase = MediaPhase.Error)
                }
            }
        }
    }
    private suspend fun readImage(http: OkHttpClient, uri: String): Bitmap = suspendCancellableCoroutine { cont ->
        val call = http.newCall(Request.Builder().url(uri).build())
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val bitmap = response.use {
                        val body = it.body ?: throw IOException("Empty image")
                        val limit = 12 * 1024 * 1024
                        if (!it.isSuccessful) throw ImageFailure(MediaFailure.Source)
                        if (body.contentLength() > limit) throw ImageFailure(MediaFailure.Format)
                        val out = ByteArrayOutputStream()
                        val input = body.byteStream(); val buffer = ByteArray(16384)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (out.size() + n > limit) throw ImageFailure(MediaFailure.Format)
                            out.write(buffer, 0, n)
                        }
                        val data = out.toByteArray()
                        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(data, 0, data.size, options)
                        if (options.outWidth <= 0 || options.outHeight <= 0 || options.outWidth.toLong()*options.outHeight > 80_000_000 ||
                            options.outMimeType !in setOf("image/jpeg","image/png")) throw ImageFailure(MediaFailure.Format)
                        options.inJustDecodeBounds = false
                        while (max(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 2048)
                            options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                        BitmapFactory.decodeByteArray(data, 0, data.size, options) ?: throw ImageFailure(MediaFailure.Format)
                    }
                    cont.resume(bitmap)
                } catch (e: IOException) { cont.resumeWithException(e) }
            }
        })
    }
}
