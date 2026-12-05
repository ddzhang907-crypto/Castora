package com.echo.xcast.render

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/** One system focus owner for the entire receiver, independent of the number of players. */
class AndroidAudioFocusDriver(context: Context) : AudioFocusDriver {
    override var changed: (Boolean) -> Unit = {}
    private val manager = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var allowed = false
    private var requested = false
    private var needed = false
    private val listener = AudioManager.OnAudioFocusChangeListener { event ->
        handler.post {
            if (requested) {
                allowed = needed && event == AudioManager.AUDIOFOCUS_GAIN
                changed(allowed)
            }
        }
    }
    private val request = if (Build.VERSION.SDK_INT >= 26) AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener(listener, handler)
        .build() else null

    @Suppress("DEPRECATION")
    override fun update(needed: Boolean, retry: Boolean): Boolean {
        this.needed = needed
        if (!needed) {
            if (requested) {
                if (Build.VERSION.SDK_INT >= 26) manager.abandonAudioFocusRequest(request!!)
                else manager.abandonAudioFocus(listener)
            }
            requested = false
            allowed = false
        } else if (!requested || (retry && !allowed)) {
            requested = true
            val result = if (Build.VERSION.SDK_INT >= 26) manager.requestAudioFocus(request!!)
            else manager.requestAudioFocus(listener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
            allowed = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        return allowed
    }
}
