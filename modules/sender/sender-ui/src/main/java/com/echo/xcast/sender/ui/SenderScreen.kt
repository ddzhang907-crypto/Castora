package com.echo.xcast.sender.ui

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import com.echo.xcast.sender.api.*
import com.echo.xcast.ui.assets.*
import com.echo.xcast.sender.ui.databinding.SenderScreenBinding
import kotlinx.coroutines.*

/** View-only host. All discovery, media I/O and session commands enter through contracts/callbacks. */
class SenderScreen(context: Context, private val controller: SenderController, private val catalog: MediaCatalog) : FrameLayout(context) {
    private val b = SenderScreenBinding.inflate(LayoutInflater.from(context), this, true)
    private val scope = MainScope()
    private var kind: MediaKind? = null
    private val items = mutableListOf<MediaEntry>()
    private val photos = linkedMapOf<String, MediaEntry>()
    private val photoUrisToRestore = linkedSetOf<String>()
    private val chosen = linkedSetOf<MediaEntry>()
    private var selecting = false
    private var page = 0
    private var load: Job? = null
    private var loadRevision = 0
    private var dialog: AlertDialog? = null
    private var controlSheet: MediaControlsSheet? = null
    private var mirrorDeviceId: String? = null
    private var mirrorSending = false
    private var mirrorPresented = false
    var stopMirror: () -> Unit = {}
    private var mirrorActive = false
    private val images = android.util.LruCache<String, android.graphics.Bitmap>(32)
    private val imageJobs = mutableMapOf<String, Job>()
    private val failedImages = mutableSetOf<String>()
    private val adapter = Rows()
    private var appearance: SenderThemeSpec? = null
    private var restoredSelection = emptySet<String>()
    private var restoredPosition = 0
    private var settingsDialog: SenderSettingsDialog? = null
    private var actionDialog: SenderActionDialog? = null
    private var searchingDevices = false
    private var discoveryMessage: String? = null
    var connectionPhase: DevicePhase? = null
        set(value) { field = value; renderDiscovery() }
    var devices: List<SenderDevice> = emptyList()
        set(value) { field = value; renderDiscovery() }
    var selectedDevice: SenderDevice? = null
        set(value) { field = value; renderDiscovery() }
    var connectedDeviceId: String? = null
        set(value) { field = value; renderDiscovery() }
    var selectDevice: (SenderDevice) -> Unit = {}
    var refreshDevices: () -> Unit = {}
    var mirror: () -> Unit = {}
    var requestLibrary: (MediaKind) -> Unit = {}
    var importFiles: (MediaKind) -> Unit = {}
    var pickPhotos: () -> Unit = {}
    var cast: (List<MediaEntry>) -> Unit = {}
    var managePermissions: () -> Unit = {}
    var mirrorSettings: () -> Unit = {}
    private val headerTitle = androidx.compose.runtime.mutableStateOf("Castora")
    private val headerInk = androidx.compose.runtime.mutableIntStateOf(context.getColor(R.color.sender_text_primary))
    init {
        b.heading.setContent { SenderHeading(headerTitle.value, headerInk.intValue) }
        b.status.visibility = View.GONE
        b.status.doAfterTextChanged { b.status.visibility = if (it.isNullOrBlank()) View.GONE else View.VISIBLE }
        val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        listOf(b.video to VisualRole.FILM,
            b.music to VisualRole.MUSIC, b.photo to VisualRole.PHOTO).forEach { (button, role) ->
            button.setVisualIcon(role, 22, top = !landscape)
        }
        if (landscape) {
            val padding = dp(16)
            b.root.setPadding(padding, dp(8), padding, dp(8))
            (b.heading.parent as View).layoutParams.height = dp(48)
            (b.refreshDevices.parent as View).minimumHeight = dp(56)
            b.entries.orientation = LinearLayout.HORIZONTAL
            b.entries.gravity = Gravity.CENTER_VERTICAL
            b.mirror.layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
            b.actionHint.visibility = View.GONE
            (b.photo.parent as View).layoutParams = LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 2f).apply { marginStart = padding }
            listOf(b.mirror, b.photo, b.video, b.music).forEach { it.minHeight = dp(48); it.minimumHeight = dp(48) }
            b.emptyDevices.getChildAt(0).visibility = View.GONE
        }
        b.home.setVisualIcon(VisualRole.BACK, 20)
        b.search.setVisualIcon(VisualRole.SEARCH, 20)
        b.pickPhotos.setVisualIcon(VisualRole.PHOTO, 20)
        b.mini.setVisualIcon(VisualRole.CAST, 24)
        applyTheme(SenderThemeSpec())
        b.deviceList.select = { selectDevice(it) }
        b.refreshDevices.setOnClickListener { refreshDevices() }
        b.mirror.setOnClickListener {
            val selected = selectedDevice
            if (mirrorActive && selected?.id == mirrorDeviceId) stopMirror()
            else if (selected?.mirrorPort == null) open(MediaKind.VIDEO)
            else mirror()
        }
        b.video.setOnClickListener { open(MediaKind.VIDEO) }
        b.music.setOnClickListener { open(MediaKind.MUSIC) }
        b.photo.setOnClickListener { open(MediaKind.PHOTO); pickPhotos() }
        b.pickPhotos.setOnClickListener { pickPhotos() }
        b.home.setOnClickListener { home() }
        b.selectedTarget.setOnClickListener { home(); b.deviceList.requestFocus() }
        b.settings.setOnClickListener {
            settingsDialog?.dismiss()
            settingsDialog = SenderSettingsDialog(context, { selectedDevice }, { managePermissions() }, { mirrorSettings() },
                appearance ?: SenderThemeSpec()).also { panel ->
                panel.show { if (settingsDialog === panel) settingsDialog = null }
            }
        }
        b.importFiles.setOnClickListener { kind?.let(importFiles) }
        b.selected.setOnClickListener {
            if (chosen.isNotEmpty()) cast(if (kind == MediaKind.PHOTO) chosen.sortedByDescending { it.timestampMs } else chosen.toList())
            else { selecting = !selecting; selectionChanged() }
        }
        b.search.doAfterTextChanged { adapter.notifyDataSetChanged() }
        b.list.adapter = adapter
        b.list.setOnItemClickListener { _, _, position, _ ->
            val item = adapter.values()[position]
            if (selecting) {
                if (!chosen.remove(item) && chosen.size < 256) chosen += item
                selectionChanged()
            } else preview(item)
        }
        b.list.setOnItemLongClickListener { _, _, position, _ ->
            selecting = true; chosen += adapter.values()[position]; selectionChanged(); true
        }
        b.more.setOnClickListener { loadLibrary(false) }
        b.mini.setOnClickListener { if (mirrorActive && !controller.state.value.active) stopMirror() else controls() }
        scope.launch { controller.state.collect { s ->
            if (!mirrorActive || s.active) {
                b.mini.visibility = if (s.active || s.phase == CastPhase.FAILED) View.VISIBLE else View.GONE
                b.mini.text = "${s.item?.title.orEmpty()}  ·  ${castPhaseLabel(context, s.phase)}\n${s.device?.name.orEmpty()}  ›"
            }
            if (s.message.isNotBlank()) b.status.text = SenderMessages.display(context, s.message)
            renderDiscovery()
        } }
    }
    fun notice(text: String) { b.status.text = text }
    fun discoveryState(searching: Boolean, message: String? = null) {
        searchingDevices = searching; discoveryMessage = message; renderDiscovery()
    }
    fun focusDevices() {
        dialog?.dismiss()
        home(); b.deviceList.requestFocus()
        notice(context.getString(R.string.sender_choose_from_list))
    }
    fun confirmAction(title: String, message: String, confirm: String, cancel: String, confirmed: () -> Unit) {
        actionDialog?.dismiss()
        actionDialog = SenderActionDialog(context, title, message, confirm, cancel,
            appearance ?: SenderThemeSpec(), confirmed).also { panel ->
            panel.show { if (actionDialog === panel) actionDialog = null }
        }
    }
    private fun renderDiscovery() {
        val message = discoveryMessage ?: when {
            searchingDevices -> context.getString(R.string.sender_searching_devices)
            devices.isEmpty() -> context.getString(R.string.sender_devices_empty_short)
            else -> context.getString(R.string.sender_devices_found, devices.size)
        }
        b.deviceStatus.text = message
        b.refreshDevices.showDiscoveryProgress(searchingDevices)
        val active = mirrorActive || controller.state.value.active
        val activeId = mirrorDeviceId ?: controller.state.value.takeIf { it.active }?.device?.id
        val selectedActive = active && selectedDevice?.id == activeId
        val phase = devicePhase(selectedDevice != null, selectedDevice?.id == connectedDeviceId, selectedActive, connectionPhase)
        b.deviceList.render(devices, selectedDevice, connectedDeviceId, appearance ?: SenderThemeSpec(), phase, active, activeId)
        b.emptyDevices.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
        b.mirror.isEnabled = phase in listOf(DevicePhase.READY, DevicePhase.CASTING)
        b.mirror.setText(if (mirrorActive && selectedActive) R.string.sender_stop_direct else if (selectedDevice != null && selectedDevice?.mirrorPort == null)
            R.string.sender_choose_content else R.string.sender_start_casting)
        b.actionHint.setText(when {
            mirrorPresented -> R.string.sender_display_confirmed
            mirrorSending -> R.string.sender_wait_for_display
            mirrorActive -> R.string.sender_connecting_inline
            active -> R.string.sender_casting_inline
            else -> R.string.sender_share_screen_hint
        })
        if (mirrorActive) {
            b.mini.visibility = if (selectedActive) View.GONE else View.VISIBLE
            b.mini.setText(R.string.sender_stop_direct)
        }
        b.selectedTarget.text = selectedDevice?.let { context.getString(R.string.sender_target_label, it.name) }
            ?: context.getString(R.string.sender_choose_device_title)
        b.settings.visibility = if (active) View.GONE else View.VISIBLE
        if (active) { settingsDialog?.dismiss(); settingsDialog = null }
    }
    fun mirrorState(active: Boolean, deviceId: String? = null, sending: Boolean = false, presented: Boolean = false) {
        mirrorActive = active
        mirrorDeviceId = deviceId
        mirrorSending = sending
        mirrorPresented = presented
        if (!controller.state.value.active) {
            b.mini.visibility = View.GONE
            b.mini.text = context.getString(R.string.sender_text_mirror_active)
        }
        renderDiscovery()
    }
    fun saveUiState(out: android.os.Bundle) {
        out.putString("library_kind", kind?.name); out.putString("library_search", b.search.text.toString())
        out.putStringArrayList("library_selection", ArrayList(chosen.map { it.uri }))
        out.putStringArrayList("library_photos", ArrayList(photos.keys + photoUrisToRestore))
        out.putBoolean("library_selecting", selecting); out.putInt("library_position", b.list.firstVisiblePosition)
    }
    fun restoreUiState(state: android.os.Bundle?) {
        photoUrisToRestore += state?.getStringArrayList("library_photos").orEmpty()
        state?.getString("library_kind")?.let { open(MediaKind.valueOf(it)) }
        b.search.setText(state?.getString("library_search").orEmpty())
        selecting = state?.getBoolean("library_selecting") == true
        restoredSelection = state?.getStringArrayList("library_selection")?.toSet().orEmpty()
        restoredPosition = state?.getInt("library_position") ?: 0
        if (kind == MediaKind.PHOTO) reloadLibrary()
    }
    fun home(): Boolean {
        if (kind == null) return false
        kind = null; load?.cancel(); loadRevision++; items.clear(); chosen.clear(); selecting = false; restoredSelection = emptySet()
        b.entryScroll.visibility = View.VISIBLE; b.entries.visibility = View.VISIBLE; b.selectedTarget.visibility = View.GONE
        b.libraryBody.visibility = View.GONE; b.libraryTools.visibility = View.GONE; b.more.visibility = View.GONE
        headerTitle.value = "Castora"; b.search.setText(""); adapter.notifyDataSetChanged(); b.status.text = ""
        b.home.visibility = View.GONE
        return true
    }
    private fun open(value: MediaKind) {
        b.home.visibility = View.VISIBLE
        kind = value; chosen.clear(); selecting = false; restoredSelection = emptySet(); selectionChanged()
        b.list.numColumns = when (value) { MediaKind.MUSIC -> 1; MediaKind.VIDEO -> 2; MediaKind.PHOTO -> 3 }
        b.entryScroll.visibility = View.GONE; b.entries.visibility = View.GONE; b.selectedTarget.visibility = View.VISIBLE
        b.libraryBody.visibility = View.VISIBLE; b.libraryTools.visibility = View.VISIBLE
        b.emptyArtwork.visibility = View.GONE
        b.pickPhotos.visibility = if (value == MediaKind.PHOTO) View.VISIBLE else View.GONE
        headerTitle.value = when (value) { MediaKind.VIDEO -> context.getString(R.string.sender_text_video); MediaKind.MUSIC -> context.getString(R.string.sender_text_music); MediaKind.PHOTO -> context.getString(R.string.sender_text_photos) }
        b.search.setText(""); requestLibrary(value)
    }
    fun reloadLibrary() { if (kind != null) loadLibrary(true) }
    private fun loadLibrary(reset: Boolean) {
        val type = kind ?: return
        load?.cancel(); val revision = ++loadRevision
        if (reset) { page = 0; items.clear(); failedImages.clear() }
        if (type == MediaKind.PHOTO) {
            renderPhotos()
            if (photoUrisToRestore.isEmpty()) return
            val pending = photoUrisToRestore.toList()
            load = scope.launch {
                val restored = pending.mapNotNull { uri ->
                    try { catalog.inspect(uri, MediaKind.PHOTO) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { null }
                }
                if (revision != loadRevision) return@launch
                restored.forEach { photos.putIfAbsent(it.uri, it) }
                photoUrisToRestore.removeAll(pending.toSet())
                renderPhotos()
            }
            return
        }
        b.status.text = context.getString(R.string.sender_text_loading_media)
        load = scope.launch {
            try {
                val next = catalog.list(type, page * 100)
                if (revision != loadRevision) return@launch
                items += next; page++
                chosen += next.filter { it.uri in restoredSelection }
                selectionChanged()
                b.more.visibility = if (next.size == 100) View.VISIBLE else View.GONE
                b.status.text = if (items.isEmpty()) context.getString(R.string.sender_text_empty_media) else context.getString(R.string.sender_text_media_loaded, items.size)
                adapter.notifyDataSetChanged()
                if (restoredPosition > 0) { b.list.setSelection(restoredPosition.coerceAtMost(items.lastIndex)); restoredPosition = 0 }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: SecurityException) { notice(context.getString(R.string.sender_text_library_permission)) }
            catch (_: Exception) { notice(context.getString(R.string.sender_text_library_failed)) }
        }
    }
    fun imported(entries: List<MediaEntry>) {
        if (entries.isEmpty()) return
        entries.filter { it.kind == MediaKind.PHOTO }.forEach { photos[it.uri] = it }
        val visible = entries.filter { it.kind == kind }.distinctBy { it.uri }
        if (visible.isEmpty()) return
        restoredSelection = emptySet()
        chosen.clear(); chosen += visible.take(256); selecting = true
        if (kind == MediaKind.PHOTO) renderPhotos()
        else {
            items.addAll(0, visible.filter { e -> items.none { it.uri == e.uri } })
            b.status.text = context.getString(R.string.sender_text_media_loaded, items.size)
            selectionChanged()
        }
        if (visible.size == 1) preview(visible.single())
    }
    private fun renderPhotos() {
        items.clear(); items += photos.values.sortedByDescending { it.timestampMs }
        chosen += items.filter { it.uri in restoredSelection }
        restoredSelection = restoredSelection - items.map { it.uri }.toSet()
        b.more.visibility = View.GONE
        b.status.text = if (items.isEmpty()) context.getString(R.string.sender_photos_empty)
            else context.getString(R.string.sender_photos_loaded, items.size)
        selectionChanged()
        if (restoredPosition > 0 && items.isNotEmpty()) {
            b.list.setSelection(restoredPosition.coerceAtMost(items.lastIndex)); restoredPosition = 0
        }
    }
    private fun selectionChanged() {
        b.selected.text = if (chosen.isNotEmpty()) context.getString(R.string.sender_text_selected_count, chosen.size) else if (selecting) context.getString(R.string.sender_text_cancel_selection) else context.getString(R.string.sender_text_select)
        adapter.notifyDataSetChanged()
    }
    private fun preview(item: MediaEntry) {
        val image = ImageView(context).apply { adjustViewBounds = true; minimumHeight = dp(180); maxHeight = dp(280); scaleType = ImageView.ScaleType.FIT_CENTER }
        scope.launch { catalog.thumbnail(item)?.let { bytes -> image.setImageBitmap(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) } }
        dialog?.dismiss()
        dialog = AlertDialog.Builder(context).setTitle(item.title).setMessage(listOf(item.artist, item.album).filter { it.isNotBlank() }.joinToString(" · "))
            .setView(image).setNegativeButton(context.getString(R.string.sender_text_back), null).setPositiveButton(context.getString(R.string.sender_text_cast)) { _, _ -> cast(listOf(item)) }.show()
    }
    private fun controls() {
        dialog?.dismiss()
        controlSheet = MediaControlsSheet(context, controller, catalog, cast, appearance)
        dialog = controlSheet!!.show()
    }
    fun applyTheme(theme: SenderThemeSpec) {
        appearance = theme
        b.root.background = SenderBackdrop(context, theme)
        fun bind(view: View) {
            if (view is InlineDeviceList) return
            if (view is TextView) view.setTextColor(theme.text)
            if (view is Button) view.styleSenderButton(theme, view === b.mirror || view === b.selected)
            if (view is ViewGroup) for (i in 0 until view.childCount) bind(view.getChildAt(i))
        }
        bind(b.root); headerInk.intValue = theme.text; b.status.setTextColor(theme.secondaryText)
        b.actionHint.setTextColor(theme.secondaryText)
        b.deviceStatus.setTextColor(theme.secondaryText)
        for ((button, role) in listOf(b.refreshDevices to VisualRole.REFRESH, b.settings to VisualRole.SETTINGS)) {
            button.styleSenderButton(theme)
            button.setImageDrawable(theme.assets.drawable(context, role, android.content.res.ColorStateList.valueOf(theme.secondaryText)))
        }
        b.search.setHintTextColor(theme.secondaryText)
        b.root.applyVisualAssets(theme.assets, theme.secondaryText, theme.text)
        controlSheet?.applyTheme(theme)
        settingsDialog?.applyTheme(theme)
        actionDialog?.applyTheme(theme)
        renderDiscovery()
        adapter.notifyDataSetChanged()
    }
    private inner class Rows : BaseAdapter() {
        override fun notifyDataSetChanged() {
            super.notifyDataSetChanged()
            b.emptyArtwork.visibility = if (kind != null && count == 0) View.VISIBLE else View.GONE
        }
        fun values() = items.filter { b.search.text.toString().let { q -> q.isBlank() || listOf(it.title, it.artist, it.album).any { v -> v.contains(q, true) } } }
        override fun getCount() = values().size
        override fun getItem(position: Int) = values()[position]
        override fun getItemId(position: Int) = getItem(position).uri.hashCode().toLong()
        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val item = getItem(position)
            val row = old as? LinearLayout ?: LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)); minimumHeight = dp(88)
                setBackgroundResource(R.drawable.sender_card)
                addView(ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }, LinearLayout.LayoutParams(dp(64), dp(64)))
                addView(TextView(context).apply { textSize = 16f; setPadding(dp(12), 0, 0, 0); maxLines = 3 },
                    LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            }
            val grid = item.kind != MediaKind.MUSIC
            appearance?.let { theme ->
                row.background = GradientDrawable().apply { setColor(theme.card); cornerRadius = dp(18).toFloat() }
                (row.getChildAt(1) as TextView).setTextColor(theme.text)
            }
            row.orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            val image = row.getChildAt(0) as ImageView
            image.layoutParams = LinearLayout.LayoutParams(if (grid) LayoutParams.MATCH_PARENT else dp(64), if (grid) dp(100) else dp(64))
            (row.getChildAt(1) as TextView).apply {
                layoutParams = if (grid) LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(50))
                    else LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
                textSize = if (grid) 14f else 16f
            }
            (row.getChildAt(1) as TextView).text = "${if (item in chosen) "✓  " else ""}${item.title}\n${item.artist.ifBlank { item.album }}"
            val cached = images.get(item.uri)
            if (cached != null) image.setImageBitmap(cached)
            else image.setImageDrawable((appearance?.assets ?: VisualAssets.DEFAULT).drawable(context, when (item.kind) {
                MediaKind.PHOTO -> VisualRole.PHOTO; MediaKind.VIDEO -> VisualRole.FILM; MediaKind.MUSIC -> VisualRole.MUSIC_PLACEHOLDER
            }, android.content.res.ColorStateList.valueOf(appearance?.accent ?: context.getColor(R.color.sender_accent))))
            image.scaleType = if (cached != null || item.kind == MediaKind.MUSIC) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            if (images.get(item.uri) == null && item.uri !in imageJobs && item.uri !in failedImages) imageJobs[item.uri] = scope.launch {
                val data = catalog.thumbnail(item)
                val bitmap = data?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                if (bitmap != null) images.put(item.uri, bitmap) else failedImages += item.uri
                imageJobs.remove(item.uri)
                adapter.notifyDataSetChanged()
            }
            return row
        }
    }
    override fun onDetachedFromWindow() { b.refreshDevices.clearAnimation(); scope.cancel(); dialog?.dismiss(); settingsDialog?.dismiss(); actionDialog?.dismiss(); super.onDetachedFromWindow() }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
