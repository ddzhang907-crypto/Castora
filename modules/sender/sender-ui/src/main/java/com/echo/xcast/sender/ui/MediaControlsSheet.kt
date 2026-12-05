package com.echo.xcast.sender.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.echo.xcast.sender.api.*
import com.echo.xcast.ui.assets.*
import kotlinx.coroutines.*

/** A live projection of the session. Commands always capture the displayed generation. */
internal class MediaControlsSheet(private val context: Context, private val controller: SenderController,
    private val catalog: MediaCatalog, private val retry: (List<MediaEntry>) -> Unit,
    private var appearance: SenderThemeSpec? = null) {
    private val scope = MainScope()
    private var state = controller.state.value
    private var dragging = false
    private var volumeDragging = false
    private var artwork: Job? = null
    private var shownUri: String? = null
    private var hasArtwork = false
    private fun placeholder() {
        hasArtwork = false
        cover.setImageDrawable((appearance?.assets ?: VisualAssets.DEFAULT).drawable(context,
            when (state.item?.kind) { MediaKind.MUSIC -> VisualRole.MUSIC_PLACEHOLDER; MediaKind.PHOTO -> VisualRole.PHOTO; else -> VisualRole.FILM },
            android.content.res.ColorStateList.valueOf(appearance?.accent ?: context.getColor(R.color.sender_accent))))
    }
    private val layout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; setPadding(dp(24), dp(16), dp(24), dp(24))
    }
    private val title = TextView(context).apply { textSize = 22f; maxLines = 2 }
    private val subtitle = TextView(context).apply { textSize = 14f; setPadding(0, dp(8), 0, dp(16)) }
    private val cover = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
    private val timeline = TextView(context)
    private val seek = SeekBar(context).apply { max = 1000 }
    private val volumeLabel = TextView(context).apply { text = context.getString(R.string.sender_text_tv_volume) }
    private val volume = SeekBar(context).apply { max = 100 }
    private lateinit var dialog: AlertDialog
    private fun command(block: suspend (SenderSnapshot) -> Unit) {
        val displayed = state
        scope.launch { block(displayed) }
    }
    private fun button(label: String, role: VisualRole, action: () -> Unit): Button = Button(context, null, 0, R.style.SenderButton).apply {
        text = label; setOnClickListener { action() }
        setVisualIcon(role, 20)
        this@MediaControlsSheet.layout.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(8) })
    }
    fun show(): AlertDialog {
        layout.addView(title); layout.addView(subtitle)
        layout.addView(cover, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(120)))
        val previous = button(context.getString(R.string.sender_text_previous), VisualRole.PREVIOUS) { command { controller.next(it.generation, -1) } }
        val toggle = button(context.getString(R.string.sender_text_play), VisualRole.PLAY) { command {
            if (it.phase == CastPhase.FAILED) retry(listOfNotNull(it.item))
            else if (it.item?.kind == MediaKind.PHOTO) controller.slideshow(it.generation, !it.slideshow, it.intervalSeconds, it.loop)
            else controller.playPause(it.generation)
        } }
        val next = button(context.getString(R.string.sender_text_next), VisualRole.NEXT) { command { controller.next(it.generation, 1) } }
        val transport = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(previous, toggle, next).forEachIndexed { index, button ->
            layout.removeView(button); button.minWidth = 0; button.minimumWidth = 0; button.textSize = 14f
            button.setPadding(dp(8), 0, dp(8), 0)
            transport.addView(button, LinearLayout.LayoutParams(0, dp(56), if (index == 1) 1.8f else 1f))
        }
        previous.setVisualIcon(VisualRole.PREVIOUS, 16, top = true)
        next.setVisualIcon(VisualRole.NEXT, 16, top = true)
        layout.addView(transport, 3)
        layout.addView(timeline); layout.addView(seek)
        seek.setOnSeekBarChangeListener(listener({ dragging = it }) { value -> command {
            controller.seek(it.generation, value * (it.remote?.durationMs ?: 0) / 1000)
        } })
        val interval = button(context.getString(R.string.sender_text_interval_default), VisualRole.SETTINGS) {
            val displayed = state
            AlertDialog.Builder(context).setTitle(context.getString(R.string.sender_text_slideshow_interval)).setItems(arrayOf(context.getString(R.string.sender_text_seconds_three), context.getString(R.string.sender_text_seconds_five), context.getString(R.string.sender_text_seconds_ten))) { _, i ->
                scope.launch { controller.slideshow(displayed.generation, displayed.slideshow, listOf(3, 5, 10)[i], displayed.loop) }
            }.show()
        }
        val loop = button(context.getString(R.string.sender_text_loop_off), VisualRole.REFRESH) { command { controller.slideshow(it.generation, it.slideshow, it.intervalSeconds, !it.loop) } }
        layout.addView(volumeLabel); layout.addView(volume)
        volume.setOnSeekBarChangeListener(listener({ volumeDragging = it }) { value -> command { controller.volume(it.generation, value) } })
        val mute = button(context.getString(R.string.sender_text_mute), VisualRole.VOLUME) { command { controller.mute(it.generation, it.remote?.muted != true) } }
        val queue = button(context.getString(R.string.sender_text_cast_queue), VisualRole.GRID) {
            val displayed = state
            AlertDialog.Builder(context).setTitle(context.getString(R.string.sender_text_cast_queue)).setSingleChoiceItems(
                displayed.queue.map { it.title }.toTypedArray(), displayed.index) { chooser, index ->
                chooser.dismiss(); scope.launch { controller.next(displayed.generation, index - displayed.index) }
            }.setNegativeButton(context.getString(R.string.sender_text_close), null).show()
        }
        button(context.getString(R.string.sender_text_stop_casting), VisualRole.STOP) { command { controller.stop(it.generation); dialog.dismiss() } }
        val scroll = ScrollView(context).apply { addView(layout) }
        dialog = AlertDialog.Builder(context).setView(scroll).setNegativeButton(context.getString(R.string.sender_text_collapse), null).create()
        dialog.setOnDismissListener { scope.cancel() }
        dialog.show()
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (context.resources.displayMetrics.heightPixels * 0.86).toInt())
            setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
                setColor(appearance?.card ?: context.getColor(R.color.sender_surface_card)); cornerRadius = dp(24).toFloat()
            })
        }
        applyTheme(appearance ?: SenderThemeSpec())
        scope.launch {
            controller.state.collect { value ->
                state = value
                if (!value.active && value.phase != CastPhase.FAILED) { dialog.dismiss(); return@collect }
                val photo = value.item?.kind == MediaKind.PHOTO
                val remote = value.remote
                title.text = value.item?.title
                subtitle.text = "${value.device?.name.orEmpty()} · ${castPhaseLabel(context, value.phase)}" +
                    value.message.takeIf { it.isNotBlank() }?.let { "\n${SenderMessages.display(context, it)}" }.orEmpty()
                if (shownUri != value.item?.uri) {
                    shownUri = value.item?.uri; artwork?.cancel()
                    placeholder()
                    val item = value.item
                    artwork = scope.launch { item?.let { catalog.thumbnail(it) }?.let {
                        BitmapFactory.decodeByteArray(it, 0, it.size)?.let { bitmap -> hasArtwork = true; cover.setImageBitmap(bitmap) }
                    } }
                }
                previous.isEnabled = value.active && value.index > 0
                next.isEnabled = value.active && value.index < value.queue.lastIndex
                previous.alpha = if (previous.isEnabled) 1f else .38f
                next.alpha = if (next.isEnabled) 1f else .38f
                toggle.text = when {
                    value.phase == CastPhase.FAILED -> context.getString(R.string.sender_text_retry_item)
                    photo -> if (value.slideshow) context.getString(R.string.sender_text_pause_slideshow) else context.getString(R.string.sender_text_play_slideshow)
                    value.phase == CastPhase.PLAYING -> context.getString(R.string.sender_text_pause)
                    else -> context.getString(R.string.sender_text_play)
                }
                toggle.isEnabled = value.phase == CastPhase.FAILED || value.phase in setOf(CastPhase.PLAYING, CastPhase.PAUSED, CastPhase.ENDED) &&
                    (photo || value.phase != CastPhase.PLAYING || remote?.canPause == true)
                toggle.setVisualIcon(if (value.phase == CastPhase.FAILED) VisualRole.REFRESH else if (photo && value.slideshow || !photo && value.phase == CastPhase.PLAYING) VisualRole.PAUSE else VisualRole.PLAY, 20)
                listOf(timeline, seek).forEach { it.visibility = if (photo) View.GONE else View.VISIBLE }
                listOf(interval, loop).forEach { it.visibility = if (photo) View.VISIBLE else View.GONE }
                interval.text = context.getString(R.string.sender_text_interval, value.intervalSeconds); loop.text = if (value.loop) context.getString(R.string.sender_text_loop_on) else context.getString(R.string.sender_text_loop_off)
                timeline.text = "${time(remote?.positionMs ?: 0)} / ${time(remote?.durationMs ?: 0)}"
                seek.isEnabled = remote?.canSeek == true
                if (!dragging) seek.progress = if ((remote?.durationMs ?: 0) > 0) (remote!!.positionMs * 1000 / remote.durationMs).toInt() else 0
                listOf(volume, volumeLabel).forEach { it.visibility = if (!photo && remote?.canVolume == true) View.VISIBLE else View.GONE }
                if (!volumeDragging) volume.progress = remote?.volume ?: 0
                mute.visibility = if (!photo && remote?.canMute == true) View.VISIBLE else View.GONE
                mute.text = if (remote?.muted == true) context.getString(R.string.sender_text_unmute) else context.getString(R.string.sender_text_mute)
                mute.setVisualIcon(if (remote?.muted == true) VisualRole.MUTE else VisualRole.VOLUME, 20)
                queue.text = context.getString(R.string.sender_text_queue_position, value.index + 1, value.queue.size)
                val theme = appearance ?: SenderThemeSpec()
                layout.applyVisualAssets(theme.assets, theme.accent, theme.background)
                previous.compoundDrawablePadding = dp(2); next.compoundDrawablePadding = dp(2)
            }
        }
        return dialog
    }
    fun applyTheme(theme: SenderThemeSpec) {
        appearance = theme
        fun bind(view: View) {
            if (view is TextView) view.setTextColor(theme.text)
            if (view is Button) view.backgroundTintList = android.content.res.ColorStateList.valueOf(theme.card)
            if (view is ViewGroup) for (i in 0 until view.childCount) bind(view.getChildAt(i))
        }
        bind(layout); subtitle.setTextColor(theme.secondaryText)
        seek.progressTintList = android.content.res.ColorStateList.valueOf(theme.accent)
        volume.progressTintList = android.content.res.ColorStateList.valueOf(theme.accent)
        layout.applyVisualAssets(theme.assets, theme.accent, theme.background)
        if (!hasArtwork) placeholder()
        if (::dialog.isInitialized) dialog.window?.setBackgroundDrawable(android.graphics.drawable.GradientDrawable().apply {
            setColor(theme.card); cornerRadius = dp(24).toFloat()
        })
    }
    private fun dp(n: Int) = (n * context.resources.displayMetrics.density).toInt()
    private fun time(ms: Long) = "%d:%02d".format(ms / 60000, ms / 1000 % 60)
    private fun listener(tracking: (Boolean) -> Unit, done: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onStartTrackingTouch(seekBar: SeekBar) { tracking(true) }
        override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) = Unit
        override fun onStopTrackingTouch(seekBar: SeekBar) { tracking(false); done(seekBar.progress) }
    }
}

internal fun castPhaseLabel(context: Context, value: CastPhase) = when (value) {
    CastPhase.IDLE -> context.getString(R.string.sender_text_idle); CastPhase.PREPARING -> context.getString(R.string.sender_text_preparing); CastPhase.PLAYING -> context.getString(R.string.sender_text_playing)
    CastPhase.PAUSED -> context.getString(R.string.sender_text_paused); CastPhase.ENDED -> context.getString(R.string.sender_text_ended); CastPhase.STOPPING -> context.getString(R.string.sender_text_stopping); CastPhase.FAILED -> context.getString(R.string.sender_text_disconnected)
}
