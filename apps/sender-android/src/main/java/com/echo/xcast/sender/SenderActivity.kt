package com.echo.xcast.sender

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.capture.MirrorCaptureLauncher
import com.echo.xcast.sender.control.ReceiverCapacityExceeded
import com.echo.xcast.sender.control.probeMirrorDevice
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sdk.sender.XCastSender
import com.echo.xcast.sender.discovery.ReceiverDevice
import com.echo.xcast.sender.discovery.mergeDiscoveredDevices

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.*
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.echo.xcast.sender.api.*
import com.echo.xcast.sender.ui.DevicePhase
import com.echo.xcast.sender.ui.SenderScreen
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock

class SenderActivity : AppCompatActivity() {
    private val runtime get() = (application as SenderApplication).mediaRuntime
    private lateinit var screen: SenderScreen
    private var mirrorDiscovery: AutoCloseable? = null
    private lateinit var capture: MirrorCaptureLauncher
    private var deviceProbe: Job? = null
    private var deviceSwitch: Job? = null
    private var selectionRevision = 0
    private var mirrors = emptyList<ReceiverDevice>()
    private var mediaDevices = emptyList<SenderDevice>()
    private var scanning: Job? = null
    private var networkWatch: Job? = null
    private var discoveryLan: LanConnection? = null
    private var initialScanPending = false
    private var requestedKind: MediaKind? = null
    private var pendingFileKind: MediaKind? = null
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        if (requestedKind != null) screen.reloadLibrary()
        else if (grants.values.any { it }) refresh() else screen.discoveryState(false, getString(R.string.sender_text_lan_permission_settings))
    }
    private val picker = registerForActivityResult(object : ActivityResultContracts.OpenMultipleDocuments() {
        override fun createIntent(context: android.content.Context, input: Array<String>): Intent =
            super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }) { uris ->
        val kind = pendingFileKind ?: return@registerForActivityResult
        pendingFileKind = null
        importMedia(uris, kind)
    }
    private val photoPicker = registerForActivityResult(object : ActivityResultContracts.PickMultipleVisualMedia() {
        override fun createIntent(context: android.content.Context, input: PickVisualMediaRequest): Intent =
            super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
    }) { uris -> importMedia(uris, MediaKind.PHOTO) }

    private fun importMedia(uris: List<Uri>, kind: MediaKind) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val entries = uris.take(256).mapNotNull { uri ->
                try {
                    runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                    runtime.catalog.inspect(uri.toString(), kind)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { null }
            }
            screen.imported(entries)
            if (entries.size < uris.size) screen.notice(getString(R.string.sender_text_files_unavailable))
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingFileKind = savedInstanceState?.getString("pending_file_kind")?.let(MediaKind::valueOf)
        screen = SenderScreen(this, runtime.controller, runtime.catalog)
        capture = MirrorCaptureLauncher(this, runtime, {
            selectionRevision++
            deviceProbe?.cancelAndJoin(); deviceProbe = null
        }, screen::notice).also { it.restore(savedInstanceState) }
        setContentView(screen)
        lifecycleScope.launch { (application as SenderApplication).appearance.appearance.collect {
            screen.applyTheme(it)
            window.statusBarColor = it.background; window.navigationBarColor = it.background
            androidx.core.view.WindowInsetsControllerCompat(window, screen).apply {
                val light = androidx.core.graphics.ColorUtils.calculateLuminance(it.background) > .5
                isAppearanceLightStatusBars = light; isAppearanceLightNavigationBars = light
            }
        } }
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom); insets
        }
        screen.selectedDevice = runtime.selected
        screen.selectDevice = { device -> onDeviceClicked(device) }
        screen.refreshDevices = { refresh(clearUnconnected = true) }
        screen.requestLibrary = { requestedKind = it; mediaPermission(it) }
        screen.pickPhotos = { photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        screen.importFiles = {
            pendingFileKind = it
            picker.launch(arrayOf(when (it) { MediaKind.VIDEO -> "video/*"; MediaKind.MUSIC -> "audio/*"; MediaKind.PHOTO -> "image/*" }))
        }
        screen.cast = { entries -> cast(entries) }
        screen.stopMirror = { com.echo.xcast.sdk.sender.XCastSender.stop(this) }
        screen.mirror = {
            val device = runtime.selected
            if (ProjectionService.state.value.active && device?.id == ProjectionService.state.value.deviceId) {
                device?.let(::disconnectSelected)
            }
            else if (device == null || deviceSwitch?.isActive == true || screen.connectedDeviceId != device.id) screen.focusDevices()
            else if (device.mirrorPort == null) screen.notice(getString(R.string.sender_text_media_only))
            else {
                capture.start(device)
            }
        }
        screen.managePermissions = {
            startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        screen.mirrorSettings = { startActivity(Intent(this, MainActivity::class.java)) }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (!screen.home()) finish() }
        })
        screen.restoreUiState(savedInstanceState)
        lifecycleScope.launch {
            var lastActiveDevice = ProjectionService.state.value.takeIf { it.active }?.deviceId
            ProjectionService.state.collect {
                screen.mirrorState(it.active, it.deviceId, it.sending, it.presented)
                if (it.active) {
                    if (it.deviceId == runtime.selected?.id) screen.connectedDeviceId = it.deviceId
                }
                else if (lastActiveDevice != null) {
                    if (screen.connectedDeviceId == lastActiveDevice) screen.connectedDeviceId = null
                    screen.notice(it.message)
                }
                lastActiveDevice = if (it.active) it.deviceId else null
            }
        }
        lifecycleScope.launch {
            runtime.controller.state.collect { state ->
                if (state.active && state.device?.id == runtime.selected?.id) screen.connectedDeviceId = state.device?.id
            }
        }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("pending_file_kind", pendingFileKind?.name)
        capture.save(outState)
        screen.saveUiState(outState); super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart(); refresh(); screen.reloadLibrary()
        runtime.selected?.let { verifyDevice(it) }
        networkWatch = lifecycleScope.launch {
            while (isActive) {
                delay(2_000)
                if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) continue
                val next = withContext(Dispatchers.IO) { LanConnection.current(getSystemService(ConnectivityManager::class.java)) }
                if (next != discoveryLan) refresh(clearUnconnected = true)
            }
        }
    }
    override fun onStop() {
        networkWatch?.cancel(); networkWatch = null
        initialScanPending = true
        scanning?.cancel(); mirrorDiscovery?.close(); mirrorDiscovery = null
        screen.discoveryState(false)
        screen.connectionPhase = null
        selectionRevision++; deviceProbe?.cancel(); deviceProbe = null
        super.onStop()
    }
    private fun refresh(clearUnconnected: Boolean = false) {
        if (Build.VERSION.SDK_INT >= 37 && checkSelfPermission("android.permission.ACCESS_LOCAL_NETWORK") != PackageManager.PERMISSION_GRANTED) {
            screen.discoveryState(false, getString(R.string.sender_text_lan_permission))
            requestedKind = null; permission.launch(arrayOf("android.permission.ACCESS_LOCAL_NETWORK")); return
        }
        initialScanPending = true
        if (clearUnconnected && screen.connectedDeviceId == null && !casting()) {
            selectionRevision++; deviceProbe?.cancel(); deviceProbe = null
            mediaDevices = emptyList(); mirrors = emptyList()
            runtime.selected = null; screen.selectedDevice = null; screen.devices = emptyList()
        }
        scanning?.cancel(); mirrorDiscovery?.close(); mirrorDiscovery = null
        val lan = LanConnection.current(getSystemService(ConnectivityManager::class.java))
        if (lan != discoveryLan) { mediaDevices = emptyList(); mirrors = emptyList() }
        discoveryLan = lan
        if (lan == null) {
            initialScanPending = false; mediaDevices = emptyList(); mergeDevices()
            screen.connectedDeviceId = null
            selectionRevision++; deviceProbe?.cancel(); deviceProbe = null
            screen.discoveryState(false, getString(R.string.sender_text_connect_wifi)); return
        }
        mirrorDiscovery = XCastSender.discover(this) { targets, issue ->
            mirrors = targets.map { ReceiverDevice(it.id, it.name, it.address, it.port) }
            mergeDevices()
            if (issue != null) screen.discoveryState(false, getString(R.string.sender_text_mirror_discovery_failed))
        }
        screen.discoveryState(true)
        scanning = lifecycleScope.launch {
            while (isActive) {
                try {
                    mediaDevices = runtime.dlna.discover()
                    initialScanPending = false
                    mergeDevices(); screen.discoveryState(false)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) {
                    initialScanPending = false; mediaDevices = emptyList(); mergeDevices()
                    screen.discoveryState(false, getString(R.string.sender_text_media_discovery_failed))
                }
                delay(5_000)
            }
        }
    }
    private fun casting() = ProjectionService.state.value.active || runtime.controller.state.value.active
    private fun mergeDevices() {
        val previous = runtime.selected
        val result = mergeDiscoveredDevices(mediaDevices, mirrors, previous, screen.connectedDeviceId,
            keepSelected = casting() || capture.pending || initialScanPending)
        runtime.selected = result.selected
        screen.selectedDevice = result.selected; screen.connectedDeviceId = result.connectedId
        screen.devices = result.devices
        if (previous != null && (result.selected == null || previous.address != result.selected.address ||
                previous.mirrorPort != result.selected.mirrorPort)) {
            selectionRevision++; deviceProbe?.cancel(); deviceProbe = null
            result.selected?.let { verifyDevice(it) }
        }
    }
    private fun selectDevice(device: SenderDevice) {
        val changed = runtime.selected?.id != device.id
        runtime.selected = device; screen.selectedDevice = device
        if (changed) screen.connectedDeviceId = null
        verifyDevice(device)
    }
    private fun verifyDevice(device: SenderDevice) {
        if (capture.pending || (casting() && activeDeviceId() == device.id)) return
        val revision = ++selectionRevision
        deviceProbe?.cancel()
        screen.connectedDeviceId = null
        screen.connectionPhase = DevicePhase.CONNECTING
        val lan = LanConnection.current(getSystemService(ConnectivityManager::class.java)) ?: run {
            screen.connectionPhase = DevicePhase.FAILED
            screen.notice(getString(R.string.sender_text_connect_wifi)); return
        }
        deviceProbe = lifecycleScope.launch {
            try {
                if (device.mirrorPort != null) {
                    val prefs = getSharedPreferences("identity", MODE_PRIVATE)
                    val id = prefs.getString("id", null) ?: java.util.UUID.randomUUID().toString().also {
                        prefs.edit().putString("id", it).apply()
                    }
                    probeMirrorDevice(lan, device, id, ProjectionService.displaySize(this@SenderActivity))
                } else runtime.dlna.prepare(device)
                if (revision == selectionRevision) {
                    screen.connectedDeviceId = device.id
                    screen.connectionPhase = DevicePhase.READY
                    screen.notice("")
                }
            } catch (timeout: TimeoutCancellationException) {
                if (revision == selectionRevision) {
                    screen.connectionPhase = DevicePhase.FAILED
                    screen.notice(getString(com.echo.xcast.sender.ui.R.string.sender_network_help))
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AndroidLogSink.w("XCastSender", "Device selection failed", failure)
                if (revision == selectionRevision) {
                    screen.connectionPhase = DevicePhase.FAILED
                    val message = getString(if (failure is ReceiverCapacityExceeded) R.string.receiver_busy else R.string.failed)
                    screen.notice(message)
                    if (failure is ReceiverCapacityExceeded)
                        android.widget.Toast.makeText(this@SenderActivity, message, android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    private fun activeDeviceId() = ProjectionService.state.value.deviceId
        ?: runtime.controller.state.value.takeIf { it.active }?.device?.id

    private fun onDeviceClicked(device: SenderDevice) {
        if (capture.pending || deviceSwitch?.isActive == true) return
        if (casting() && activeDeviceId() == device.id) {
            disconnectSelected(device)
        } else if (runtime.selected?.id == device.id && !casting()) {
            disconnectSelected(device)
        } else {
            selectDevice(device)
        }
    }

    private suspend fun stopCurrentCast(): Boolean {
        if (ProjectionService.state.value.active) {
            startService(Intent(this, ProjectionService::class.java).setAction(ProjectionService.STOP))
            val stopped = withTimeoutOrNull(10_000) {
                while (ProjectionService.state.value.active) delay(50)
                true
            } == true
            if (!stopped) { screen.notice(getString(R.string.sender_text_mirror_stopping)); return false }
        }
        val state = runtime.controller.state.value
        if (state.active) runtime.controller.stop(state.generation)
        return !runtime.controller.state.value.active
    }

    private fun disconnectSelected(device: SenderDevice) {
        if (deviceSwitch?.isActive == true || capture.pending) return
        val generation = runtime.controller.state.value.generation
        val revision = selectionRevision
        screen.connectionPhase = DevicePhase.STOPPING
        deviceSwitch = lifecycleScope.launch {
            try {
                runtime.modeMutex.withLock {
                    if ((if (casting()) activeDeviceId() else runtime.selected?.id) != device.id || generation != runtime.controller.state.value.generation ||
                        revision != selectionRevision || capture.pending) return@withLock
                    selectionRevision++
                    deviceProbe?.cancelAndJoin(); deviceProbe = null
                    if (!stopCurrentCast()) return@withLock
                    if (runtime.selected?.id == device.id) {
                        runtime.selected = null; screen.connectedDeviceId = null; screen.selectedDevice = null
                    } else runtime.selected?.let(::verifyDevice)
                    screen.notice("")
                }
            } finally { screen.connectionPhase = null }
        }
    }
    private fun cast(entries: List<MediaEntry>) {
        if (entries.isEmpty()) return
        val device = runtime.selected ?: run { screen.focusDevices(); return }
        if (deviceSwitch?.isActive == true || screen.connectedDeviceId != device.id) { screen.focusDevices(); return }
        if (device.description.isBlank()) { screen.notice(getString(R.string.sender_text_no_media_support)); return }
        val state = runtime.controller.state.value
        val mirror = ProjectionService.state.value.active
        val revision = selectionRevision
        val launch = {
            begin {
                // The service may run this after the user has selected another receiver.
                if (selectionRevision != revision || runtime.selected?.id != device.id ||
                    runtime.controller.state.value.generation != state.generation) return@begin
                if (mirror) {
                    // Preflight before stopping capture; file playback needs no capture token.
                    runtime.dlna.prepare(device)
                    contentResolver.openAssetFileDescriptor(Uri.parse(entries.first().uri), "r")?.close()
                    startService(Intent(this, ProjectionService::class.java).setAction(ProjectionService.STOP))
                    withTimeout(10_000) { while (ProjectionService.state.value.active) delay(50) }
                }
                runtime.controller.start(device, entries)
            }
        }
        // The explicit Cast action is the user's confirmation. Keep target/generation guards.
        if (runtime.controller.state.value.generation == state.generation && runtime.selected?.id == device.id) launch()

    }
    private fun begin(work: suspend () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("notification_requested", false)) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_requested", true).apply()
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        runtime.pending = { try { runtime.modeMutex.withLock { work() } } catch (failure: Exception) { runOnUiThread { screen.notice(failure.message?.let { com.echo.xcast.sender.ui.SenderMessages.display(this@SenderActivity, it) } ?: getString(R.string.sender_text_cast_failed)) } } }
        startForegroundService(Intent(this, MediaCastService::class.java))
    }
    private fun mediaPermission(kind: MediaKind) {
        // Photos are explicitly granted by the system picker; no whole-library permission is needed.
        if (kind == MediaKind.PHOTO) { screen.reloadLibrary(); return }
        val permissions = if (Build.VERSION.SDK_INT < 33) arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            else when (kind) {
                MediaKind.MUSIC -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
                MediaKind.VIDEO -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
                MediaKind.PHOTO -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            } + if (Build.VERSION.SDK_INT >= 34 && kind != MediaKind.MUSIC) arrayOf(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) else emptyArray()
        val partial = Build.VERSION.SDK_INT >= 34 && kind != MediaKind.MUSIC &&
            checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        if (permissions.first().let { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED } || partial) screen.reloadLibrary()
        else permission.launch(permissions)
    }
}
