package app.castora.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import app.castora.core.MediaClock
import app.castora.core.MediaPhase
import app.castora.core.SessionCommand

/** Main-thread owner of the single platform retry for a pushed video. */
internal class PlatformVideo(
    context: Context, private val relay: PlatformMediaRelay, private var pendingPosition: Long,
    private var play: Boolean, private var paused: Boolean,
    private val picture: () -> Unit, private val size: (Int, Int) -> Unit,
    private val failed: (MediaFailure) -> Unit,
) : AutoCloseable {
    private val player = MediaPlayer()
    private val manager = context.getSystemService(AudioManager::class.java)
    private var ready = false
    private var closed = false
    private var gained = false
    private var volume = 0f
    private var phase = MediaPhase.Buffering
    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (!closed && ready) {
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                    if (player.isPlaying) player.pause()
                    gained = false; paused = true; phase = MediaPhase.Paused
                    if (change == AudioManager.AUDIOFOCUS_LOSS) play = false
                }
                AudioManager.AUDIOFOCUS_GAIN -> { gained = true; setGain(volume); if (play) start() }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player.setVolume(volume * .2f, volume * .2f)
            }
        }
    }
    fun prepare(holder: SurfaceHolder?, gain: Float) {
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        player.setDisplay(holder)
        setGain(gain)
        player.setOnPreparedListener {
            if (!closed) {
                ready = true
                if (pendingPosition > 0 && player.duration > 0) seek(pendingPosition)
                phase = if (paused) MediaPhase.Paused else MediaPhase.Stopped
                if (play) start()
            }
        }
        player.setOnVideoSizeChangedListener { _, w, h -> if (!closed && w > 0 && h > 0) size(w, h) }
        player.setOnInfoListener { _, what, _ ->
            if (!closed) when (what) {
                MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> picture()
                MediaPlayer.MEDIA_INFO_BUFFERING_START -> phase = MediaPhase.Buffering
                MediaPlayer.MEDIA_INFO_BUFFERING_END -> phase = if (play) MediaPhase.Playing else MediaPhase.Paused
            }
            false
        }
        player.setOnCompletionListener { if (!closed) { play = false; phase = MediaPhase.Ended; abandon() } }
        player.setOnErrorListener { _, what, extra ->
            if (!closed) {
                android.util.Log.w("CastoraMedia", "Platform video failed, what=$what extra=$extra")
                ready = false; phase = MediaPhase.Error; abandon()
                failed(if (extra == MediaPlayer.MEDIA_ERROR_IO || extra == MediaPlayer.MEDIA_ERROR_TIMED_OUT) MediaFailure.Network else MediaFailure.Format)
            }
            true
        }
        player.setDataSource(relay.url)
        player.prepareAsync()
    }
    fun display(holder: SurfaceHolder?) { if (!closed) player.setDisplay(holder) }
    fun setGain(value: Float) {
        volume = value
        if (value == 0f) abandon() else if (ready && play && !gained) obtain()
        player.setVolume(if (gained) value else 0f, if (gained) value else 0f)
    }
    @Suppress("DEPRECATION")
    private fun obtain() {
        gained = manager.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }
    @Suppress("DEPRECATION")
    private fun abandon() { if (gained) manager.abandonAudioFocus(focus); gained = false }
    private fun start() {
        paused = false
        if (volume > 0 && !gained) obtain()
        player.setVolume(if (gained) volume else 0f, if (gained) volume else 0f)
        player.start(); phase = MediaPhase.Playing
    }
    @Suppress("DEPRECATION")
    private fun seek(position: Long) {
        if (Build.VERSION.SDK_INT >= 26) player.seekTo(position, MediaPlayer.SEEK_CLOSEST)
        else player.seekTo(position.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }
    fun command(command: SessionCommand, position: Long?): Boolean {
        if (closed || phase == MediaPhase.Error) return false
        when (command) {
            SessionCommand.Resume -> { play = true; if (ready) start() }
            SessionCommand.Pause -> {
                play = false; paused = true
                if (ready && player.isPlaying) player.pause()
                phase = MediaPhase.Paused
            }
            SessionCommand.Seek -> {
                if (!ready || player.duration <= 0 || position == null || position < 0) return false
                seek(position.coerceAtMost(player.duration.toLong()))
            }
        }
        return true
    }
    fun sample(previous: MediaClock) = previous.copy(phase = phase,
        durationMs = if (ready) player.duration.toLong() else previous.durationMs,
        positionMs = if (ready) player.currentPosition.toLong() else pendingPosition,
        seekable = ready && player.duration > 0)
    override fun close() {
        if (closed) return
        closed = true
        try { abandon(); player.release() } finally { relay.close() }
    }
}
