package com.echo.xcast.sender

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.control.HandshakeClient
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ManualEndpoint
import com.echo.xcast.sender.discovery.ReceiverBrowser
import com.echo.xcast.sender.discovery.ReceiverDevice
import com.echo.xcast.sender.encode.SenderCodecCapabilities
import com.echo.xcast.sender.session.SenderSessionDefaults

import android.content.pm.PackageManager
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isEmpty
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.echo.xcast.sender.databinding.ActivityMainBinding
import com.echo.xcast.ui.assets.VisualAssets
import com.echo.xcast.ui.assets.VisualRole
import com.echo.xcast.ui.assets.setVisualIcon
import com.echo.xcast.sender.ui.applySenderAppearance
import com.echo.xcast.common.displayDeviceModel
import com.echo.xcast.wire.adaptive.VideoPreference
import com.echo.xcast.wire.adaptive.VideoTiers
import java.util.UUID
import kotlinx.coroutines.*

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var browser: ReceiverBrowser
    private val connectivity by lazy { getSystemService(ConnectivityManager::class.java) }
    private var lan: LanConnection? = null
    private var foreground = false
    private var watching = false
    private var client: HandshakeClient? = null
    private var connection: Job? = null
    private var emptyHint: Job? = null
    private var lanPoll: Job? = null
    private var multicast: WifiManager.MulticastLock? = null
    private var inputDialog: androidx.appcompat.app.AlertDialog? = null
    private var pendingUnmute = false
    private val audioSettings = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val granted = audioPermitted()
        binding.audioHint.setText(if (granted) R.string.audio_hint else R.string.audio_permission_denied)
        if (pendingUnmute && ProjectionService.state.value.active && granted) setAudio(true)
        pendingUnmute = false
    }
    private val overlayPermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { }
    private fun openOverlaySettings() {
        runCatching { overlayPermission.launch(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:$packageName"))) }
    }
    private val audioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        binding.audioHint.setText(if (granted) R.string.audio_hint else R.string.audio_permission_denied)
        if (pendingUnmute && ProjectionService.state.value.active && granted) setAudio(true)
        pendingUnmute = false
    }
    private val senderId by lazy {
        val prefs = getSharedPreferences("identity", MODE_PRIVATE)
        prefs.getString("id", null) ?: UUID.randomUUID().toString().also { prefs.edit { putString("id", it) } }
    }
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = networkChanged()
        override fun onLost(network: Network) = networkChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = networkChanged()
        override fun onLinkPropertiesChanged(network: Network, props: LinkProperties) = networkChanged()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.root.background = VisualAssets.DEFAULT.backdrop(this, VisualRole.SENDER_BACKDROP)
        binding.mirrorHeading.setVisualIcon(VisualRole.BRAND_SENDER, 32)
        binding.floatingControls.setVisualIcon(VisualRole.GRID)
        binding.mirrorDetails.setVisualIcon(VisualRole.SETTINGS)
        binding.refresh.setVisualIcon(VisualRole.REFRESH)
        lifecycleScope.launch {
            (application as SenderApplication).appearance.appearance.collect { binding.root.applySenderAppearance(it) }
        }
        binding.mirrorBack.setOnClickListener { finish() }
        binding.mirrorDetails.setOnClickListener { binding.technicalDetails.isVisible = !binding.technicalDetails.isVisible }
        pendingUnmute = savedInstanceState?.getBoolean("pending_unmute") ?: false
        binding.floatingControls.setOnClickListener { openOverlaySettings() }

        binding.remoteRevoke.setOnClickListener { com.echo.xcast.sender.input.SenderRemoteInput.revoke() }
        binding.remoteForget.setOnClickListener {
            com.echo.xcast.sender.input.SenderRemoteInput.revoke()
            com.echo.xcast.input.InputIdentity.forgetAll(this)
            binding.remoteStatus.text = getString(R.string.sender_text_forgot_devices)
        }
        lifecycleScope.launch {
            lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
                com.echo.xcast.sender.input.SenderRemoteInput.state.collect { control ->
                    binding.remoteStatus.text = com.echo.xcast.sender.ui.SenderMessages.display(this@MainActivity, control.message)
                    val peer = control.peer
                    if (peer == null) { inputDialog?.dismiss(); inputDialog = null }
                    else if (inputDialog == null) {
                        inputDialog = androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle(getString(R.string.sender_text_verify_control))
                            .setMessage(getString(R.string.sender_text_pair_details, peer.localFingerprint, peer.remoteFingerprint))
                            .setPositiveButton(getString(R.string.sender_text_remote_accept)) { _, _ -> com.echo.xcast.sender.input.SenderRemoteInput.approve(true); inputDialog = null }
                            .setNegativeButton(getString(R.string.sender_text_reject)) { _, _ -> com.echo.xcast.sender.input.SenderRemoteInput.approve(false); inputDialog = null }
                            .setOnCancelListener { com.echo.xcast.sender.input.SenderRemoteInput.approve(false); inputDialog = null }.show()
                    }
                }
            }
        }
        lifecycleScope.launch {
            ProjectionService.state.collect { state ->
                binding.mirrorStatus.text = if (state.active && state.message != getString(R.string.mirror_preparing))
                    getString(R.string.sender_text_sharing_hint) else state.message
                binding.mirrorTechnicalStatus.isVisible = false
                // The Activity's preview connection is closed when the Service takes ownership.
                binding.connectionStatus.isVisible = !state.active
                binding.disconnect.isVisible = !state.active
                binding.refresh.isEnabled = !state.active
                binding.allowRemoteInput.isEnabled = !state.active
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.page) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        browser = ReceiverBrowser(::showDevices) {
            emptyHint?.cancel()
            binding.discoveryStatus.setText(R.string.discovery_failed)
        }
        binding.refresh.setOnClickListener {
            if (!permitted()) requestPermissions(arrayOf(LOCAL_NETWORK), 1) else refresh(true)
        }
        binding.disconnect.setOnClickListener {
            val active = client
            binding.disconnect.isEnabled = false
            lifecycleScope.launch {
                runCatching { active?.stop() }
                if (client === active || client == null) disconnect()
            }
        }
        handleAudioIntent(intent)
    }

    private fun audioPermitted() = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestAudioPermission() {
        getSharedPreferences("permission_history", MODE_PRIVATE).edit { putBoolean("audio_requested", true) }
        audioPermission.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAudioIntent(intent)
    }

    private fun handleAudioIntent(intent: Intent) {
        if (intent.action != ENABLE_AUDIO) return
        // Consume before requesting permission so Activity recreation cannot replay the request.
        intent.action = null
        if (!ProjectionService.state.value.active || pendingUnmute) return
        if (audioPermitted()) setAudio(true)
        else {
            pendingUnmute = true
            val requested = getSharedPreferences("permission_history", MODE_PRIVATE).getBoolean("audio_requested", false)
            if (requested && !shouldShowRequestPermissionRationale(android.Manifest.permission.RECORD_AUDIO)) {
                runCatching {
                    audioSettings.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        android.net.Uri.fromParts("package", packageName, null)))
                }.onFailure {
                    pendingUnmute = false
                    binding.audioHint.setText(R.string.audio_permission_denied)
                }
            } else requestAudioPermission()
        }
    }
    private fun setAudio(enabled: Boolean) {
        startService(Intent(this, ProjectionService::class.java).setAction(ProjectionService.AUDIO)
            .putExtra(ProjectionService.WITH_AUDIO, enabled))
    }

    override fun onStart() {
        val inputAvailable = com.echo.xcast.sender.input.SystemInputAccess.available(this)
        binding.remoteInputGroup.isVisible = inputAvailable
        if (!inputAvailable) binding.allowRemoteInput.isChecked = false
        super.onStart()
        foreground = true
        binding.floatingControls.setText(if (android.provider.Settings.canDrawOverlays(this)) R.string.overlay_enabled else R.string.overlay_enable)
        connectivity.registerNetworkCallback(NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback)
        watching = true
        refresh(true)
        // Soft AP changes have no ConnectivityManager callback on many phones.
        lanPoll = lifecycleScope.launch {
            while (isActive) {
                delay(2_000)
                val next = withContext(Dispatchers.IO) { if (permitted()) LanConnection.current(connectivity) else null }
                refresh(false, next)
            }
        }
    }

    override fun onStop() {
        inputDialog?.dismiss(); inputDialog = null
        foreground = false
        lanPoll?.cancel()
        lanPoll = null
        if (watching) connectivity.unregisterNetworkCallback(callback)
        watching = false
        stopDiscovery()
        disconnect()
        lan = null
        super.onStop()
    }

    private fun networkChanged() { runOnUiThread { if (foreground) refresh(false) } }
    private fun permitted() = Build.VERSION.SDK_INT < 37 || checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    private fun refresh(force: Boolean, next: LanConnection? = if (permitted()) LanConnection.current(connectivity) else null) {
        if (!foreground) return
        if (!force && next == lan) return
        disconnect()
        stopDiscovery()
        lan = next
        if (!permitted()) { binding.discoveryStatus.setText(R.string.permission); return }
        if (next == null) { binding.discoveryStatus.setText(R.string.no_network); return }
        multicast = getSystemService(WifiManager::class.java).createMulticastLock("xcast-sender")
            .apply { setReferenceCounted(false); acquire() }
        if (!browser.start(next)) return
        intent.getStringExtra("selected_address")?.let { address ->
            val port = intent.getIntExtra("selected_port", 0)
            val id = intent.getStringExtra("selected_id")
            val name = intent.getStringExtra("selected_name").orEmpty()
            intent.removeExtra("selected_address")
            if (port > 0) connect(ManualEndpoint(address, port), id, name)
        }
        binding.discoveryStatus.setText(R.string.searching)
        emptyHint = lifecycleScope.launch {
            delay(8_000)
            if (binding.devices.isEmpty()) binding.discoveryStatus.setText(R.string.no_devices)
        }
    }

    private fun showDevices(devices: List<ReceiverDevice>) {
        binding.devices.removeAllViews()
        for (device in devices) binding.devices.addView(Button(this).apply {
            isAllCaps = false
            text = getString(R.string.device, device.name, device.address, device.port, device.id.takeLast(8))
            setOnClickListener { connect(ManualEndpoint(device.address, device.port), device.id, device.name) }
        })
        binding.discoveryStatus.text = if (devices.isEmpty()) getString(R.string.no_devices)
            else getString(R.string.devices_count, devices.size)
        if (devices.isNotEmpty()) emptyHint?.cancel()
    }

    private fun stopDiscovery() {
        emptyHint?.cancel()
        browser.stop()
        multicast?.let { if (it.isHeld) it.release() }
        multicast = null
    }

    private fun connect(endpoint: ManualEndpoint, expectedId: String?, name: String) {
        if (ProjectionService.state.value.active) return
        val network = lan ?: return
        disconnect()
        val active = HandshakeClient()
        client = active
        binding.disconnect.isEnabled = true
        binding.connectionStatus.text = getString(R.string.connecting, name)
        connection = lifecycleScope.launch {
            try {
                val offered = withContext(Dispatchers.IO) { SenderCodecCapabilities.query(ProjectionService.displaySize(this@MainActivity)) }
                active.connect(network, endpoint, expectedId, senderId, displayDeviceModel(Build.MODEL).take(128), offered) { hello, media ->
                    val (width, height) = ProjectionService.displaySize(this@MainActivity)
                    val selected = hello.media?.let { VideoTiers.ladder(media, it, width, height,
                        if ("performanceTiers" in hello.features) SenderSessionDefaults.videoPreference else VideoPreference.BALANCED).firstOrNull() }
                    withContext(Dispatchers.Main) {
                        binding.connectionStatus.text = getString(R.string.connected, hello.name)
                        binding.mediaStatus.text = when {
                            hello.media == null -> getString(R.string.negotiation_unavailable)
                            hello.busy -> getString(R.string.receiver_busy)
                            selected == null -> getString(R.string.no_common_media)
                            else -> ""
                        }
                        AndroidLogSink.i("XCastSender", "HELLO/CAPS ${endpoint.address}:${endpoint.port}; features=${hello.features}; selection=$selected")
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                AndroidLogSink.w("XCastSender", "Connection failed", failure)
                if (client === active) binding.connectionStatus.setText(R.string.failed)
            } finally {
                active.close()
                if (client === active) {
                    client = null
                    binding.disconnect.isEnabled = false
                    binding.mediaStatus.text = ""
                }
            }
        }
    }

    private fun disconnect() {
        val wasConnected = connection != null || client != null
        connection?.cancel()
        connection = null
        client?.close()
        client = null
        binding.disconnect.isEnabled = false
        binding.mediaStatus.text = ""
        if (wasConnected) binding.connectionStatus.setText(R.string.disconnected)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("pending_unmute", pendingUnmute)
        super.onSaveInstanceState(outState)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, results)
        if (requestCode == 1) refresh(true)
    }

    companion object {
        private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        internal const val ENABLE_AUDIO = "com.echo.xcast.sender.ENABLE_AUDIO"
    }
}
