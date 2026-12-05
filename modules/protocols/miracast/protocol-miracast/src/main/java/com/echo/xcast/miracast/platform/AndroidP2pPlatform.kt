package com.echo.xcast.miracast.platform

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.MacAddress
import android.net.NetworkInfo
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import com.echo.xcast.common.LogSink
import java.lang.reflect.InvocationTargetException
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** All Android P2P and hidden-system-API access is confined to this replaceable facade. */
@SuppressLint("MissingPermission")
internal class AndroidP2pPlatform(context: Context, private val log: LogSink,
    private val takeOverExistingGroup: Boolean = true) : P2pPlatform {
    private val context = context.applicationContext
    private val manager by lazy { requireNotNull(context.getSystemService(WifiP2pManager::class.java)) }
    private val mutableState = MutableStateFlow(P2pState())
    override val state = mutableState.asStateFlow()
    private var channel: WifiP2pManager.Channel? = null
    private var receiver: BroadcastReceiver? = null
    private var scope: CoroutineScope? = null
    private var ownsGroup = false
    private var wfdEnabled = false
    private var generation = 0L
    private var groupEpoch = 0L
    private var emptyClients = 0
    private val operations = Mutex()
    private val wifiChannels = AndroidWifiChannelSource(this.context, log)
    private var channelTracker = P2pChannelTracker()
    private var channelControlUnavailable = false
    private var advertisedAvailable = true
    private var createPending = false
    private var connectionObservedAtMs: Long? = null
    private var broadcastGroup: WifiP2pGroup? = null
    private var refreshJob: Job? = null
    private var peerObservations = P2pPeerObservations()
    private var negotiationMode = false
    private var goIntent: AndroidP2pGoIntent? = null
    private var negotiatedIdentity: Pair<String, String>? = null
    private var negotiatedBusy = false
    private var discoveryRunning = false
    private var nextDiscoveryAtMs = 0L

    override suspend fun start(name: String): Unit = withContext(Dispatchers.Main.immediate) {
        operations.withLock { startLocked(name) }
    }

    private suspend fun startLocked(name: String) {
        check(channel == null)
        val token = ++generation
        mutableState.value = P2pState()
        channelTracker = P2pChannelTracker()
        peerObservations = P2pPeerObservations()
        connectionObservedAtMs = null
        channelControlUnavailable = false
        advertisedAvailable = true
        try {
            check(context.getSystemService(WifiManager::class.java)?.isWifiEnabled == true) { "Enable Wi-Fi to receive Miracast; no router connection is required" }
            channel = manager.initialize(context, Looper.getMainLooper()) {
                if (token == generation) mutableState.value = P2pState(failure = "Wi-Fi Direct channel lost; restart Miracast to recover")
            } ?: error("Wi-Fi Direct channel unavailable")
            if (removeExistingP2pGroup(::group, takeOverExistingGroup) { existing ->
                log.write("XCastMiracast", "Removing existing P2P group before startup: interface=${existing.`interface`} " +
                    "isOwner=${existing.isGroupOwner} clients=${existing.clientList.size}", null)
                action { manager.removeGroup(requireNotNull(channel), it) }
            }) {
                emptyClients = 0
                log.write("XCastMiracast", "Existing P2P group released; continuing receiver startup", null)
            }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (token != generation) return
                    if (intent.action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION &&
                        intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1) == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        mutableState.value = P2pState(failure = "Wi-Fi Direct is disabled")
                    }
                    if (intent.action == WifiManager.NETWORK_STATE_CHANGED_ACTION) {
                        scope?.launch { operations.withLock { if (token == generation) observeWifi() } }
                    }
                    if (intent.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                        connectionChanged(intent, token)
                    }
                    if (intent.action == WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION) {
                        discoveryRunning = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1) ==
                            WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED
                    }
                }
            }.also {
                val filter = IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION)
                filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                filter.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
                if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(it, filter, Context.RECEIVER_EXPORTED)
                else context.registerReceiver(it, filter)
            }
            action { listener -> manager.javaClass.getMethod("setDeviceName", WifiP2pManager.Channel::class.java,
                String::class.java, WifiP2pManager.ActionListener::class.java).invoke(manager, channel, name.take(32), listener) }
            setWfd(true, true); wfdEnabled = true
            observeWifi()
            startReceiverGroup(requireNotNull(channelTracker.latest))?.let { publish(it) }
            scope?.launch {
                var emptyCount = 0
                while (isActive) {
                    delay(500)
                    try {
                        operations.withLock {
                            if (token != generation || mutableState.value.failure != null) return@launch
                            observeWifi()
                            val current = group()
                            if (current == null) {
                                if (negotiationMode) {
                                    if (negotiatedIdentity != null && ++emptyCount >= 3) negotiationGroupGone()
                                    if (negotiatedIdentity == null) discoverIfIdle()
                                } else if (++emptyCount >= 3) mutableState.value = P2pState(failure = "Wi-Fi Direct group lost")
                            } else { emptyCount = 0; publish(current) }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (failure: Exception) { mutableState.value = P2pState(failure = failure.message ?: "P2P query failed"); break }
                }
            }
            Unit
        } catch (failure: Exception) {
            withContext(NonCancellable) { stopLocked() }
            throw failure
        }
    }

    @Suppress("DEPRECATION")
    private fun connectionChanged(intent: Intent, token: Long) {
        val network = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
        if (network?.isConnected == false) {
            connectionObservedAtMs = null; broadcastGroup = null
            refreshJob?.cancel(); refreshJob = null
            scope?.launch {
                try {
                    operations.withLock {
                        if (token != generation) return@withLock
                        // Autonomous GO firmware can report disconnected while a second source joins.
                        // The existing group poll confirms departures and detects loss of the group.
                        if (!negotiationMode) return@withLock
                        val current = group()
                        if (current != null) publish(current) else negotiationGroupGone()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { log.write("XCastMiracast", "P2P disconnect refresh unavailable; polling will retry", failure) }
            }
            return
        }
        val now = System.nanoTime() / 1_000_000
        if (connectionObservedAtMs?.let { now - it <= 1000 } != true) connectionObservedAtMs = now
        broadcastGroup = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_GROUP)
        if (refreshJob?.isActive == true) return
        val known = mutableState.value.group?.peers?.map { it.address }?.toSet().orEmpty()
        refreshJob = scope?.launch {
            try {
                do {
                    val complete = operations.withLock {
                        if (token != generation || mutableState.value.failure != null) return@launch
                        val supplied = broadcastGroup.also { broadcastGroup = null }
                        val current = supplied?.takeIf { it.isGroupOwner && it.clientList.isNotEmpty() &&
                            it.`interface` == mutableState.value.group?.interfaceName } ?: group()
                        if (current != null) publish(current)
                        mutableState.value.group?.peers?.map { it.address }?.toSet()?.let { it != known && it.isNotEmpty() } == true
                    }
                    if (complete) break
                    delay(100)
                } while (System.nanoTime() / 1_000_000 - now < 1000)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                log.write("XCastMiracast", "P2P broadcast refresh unavailable; polling will retry", failure)
            }
        }
    }

    private fun observeWifi() {
        val selection = wifiChannels.read()
        channelTracker.observe(selection, SystemClock.elapsedRealtime())
        mutableState.value = mutableState.value.copy(
            pendingChannelChange = !negotiationMode && channelTracker.pending(SystemClock.elapsedRealtime()),
        )
    }

    private suspend fun startReceiverGroup(selection: P2pChannelSelection): WifiP2pGroup? =
        startP2pReceiver({ createSelectedGroup(selection) }) { failure ->
            if (group() != null) throw UncertainP2pGroupException(failure)
            log.write("XCastMiracast", "Autonomous GO failed; switching to peer discovery / GO negotiation", failure)
            // Remove any forced operating channel before the source chooses its GO channel.
            try { configureChannel(0) } catch (cancelled: CancellationException) { throw cancelled }
            catch (unavailable: Exception) { log.write("XCastMiracast", "Automatic P2P channel unavailable; keeping firmware setting", unavailable) }
            negotiationMode = true
            mutableState.value = mutableState.value.copy(pendingChannelChange = false)
            if (Build.VERSION.SDK_INT >= 33) {
                goIntent = AndroidP2pGoIntent.create(context, manager, requireNotNull(channel), log)
            } else {
                log.write("XCastMiracast", "Incoming GO intent override requires Android 13 APIs; using firmware negotiation intent", null)
            }
            discoverIfIdle()
        }

    private suspend fun discoverIfIdle() {
        if (!negotiationMode || negotiatedIdentity != null || discoveryRunning ||
            SystemClock.elapsedRealtime() < nextDiscoveryAtMs || !noPendingInvitations(emptySet())) return
        goIntent?.ensureRegistered()
        nextDiscoveryAtMs = SystemClock.elapsedRealtime() + 5000
        try {
            action { manager.discoverPeers(requireNotNull(channel), it) }
            discoveryRunning = true
            log.write("XCastMiracast", "P2P negotiation discovery started", null)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            log.write("XCastMiracast", "P2P negotiation discovery failed; retrying in 5 seconds", failure)
        }
    }

    private suspend fun negotiationGroupGone() {
        val hadGroup = negotiatedIdentity != null
        negotiatedIdentity = null
        negotiatedBusy = false
        ownsGroup = false
        emptyClients = 0
        connectionObservedAtMs = null
        mutableState.value = mutableState.value.copy(group = null, pendingChannelChange = false)
        goIntent?.connectionFinished()
        if (hadGroup) {
            discoveryRunning = false
            nextDiscoveryAtMs = 0
            log.write("XCastMiracast", "Negotiated P2P group ended; returning to discovery", null)
        }
        setWfd(true, advertisedAvailable)
    }

    private suspend fun restartNegotiation() {
        action { manager.removeGroup(requireNotNull(channel), it) }
        request(5000, "Negotiated P2P group removal") { while (group() != null) delay(100) }
        negotiationGroupGone()
        discoverIfIdle()
    }

    private suspend fun createSelectedGroup(selection: P2pChannelSelection): WifiP2pGroup {
        val result = startP2pGroupWithFallback(selection, ::configureChannel, ::createOwnedGroup) { candidate, failure ->
            log.write("XCastMiracast", "P2P channel=$candidate rejected; trying next fallback", failure)
        }
        groupEpoch++
        channelTracker.applied(selection, result.requestedChannel)
        mutableState.value = mutableState.value.copy(pendingChannelChange = false)
        val frequency = runCatching { result.group.javaClass.getMethod("getFrequency").invoke(result.group) }.getOrNull()
        log.write("XCastMiracast", "P2P target=${selection.target} requested=${result.requestedChannel} actualFrequency=$frequency", null)
        return result.group
    }

    private suspend fun configureChannel(operatingChannel: Int): Boolean {
        if (channelControlUnavailable) return false
        try {
            val method = manager.javaClass.getMethod("setWifiP2pChannels", WifiP2pManager.Channel::class.java,
                Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, WifiP2pManager.ActionListener::class.java)
            action { method.invoke(manager, channel, 0, operatingChannel, it) }
            log.write("XCastMiracast", "P2P channel configuration accepted: listen=0 operating=$operatingChannel", null)
            return true
        } catch (failure: Exception) {
            val cause = if (failure is InvocationTargetException) failure.targetException else failure
            if (cause !is NoSuchMethodException && cause !is IllegalAccessException && cause !is SecurityException) throw failure
            channelControlUnavailable = true
            log.write("XCastMiracast", "P2P channel API unavailable; using system group creation", failure)
            return false
        }
    }

    private suspend fun createOwnedGroup(): WifiP2pGroup {
        if (group() != null) throw UncertainP2pGroupException(IllegalStateException("A P2P group appeared during creation; restart Miracast"))
        try {
            createPending = true
            action(completed = { success -> createPending = false; if (success) ownsGroup = true }) {
                manager.createGroup(requireNotNull(channel), it)
            }
        } catch (timeout: P2pRequestTimeout) {
            // The service may have created the group even though the action callback was lost.
            val recovered = awaitCreatedGroup(timeout)
            ownsGroup = true; createPending = false
            return recovered
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            createPending = false
            if (group() != null) throw UncertainP2pGroupException(failure)
            throw failure
        }
        return awaitCreatedGroup()
    }

    private suspend fun awaitCreatedGroup(cause: Throwable? = null): WifiP2pGroup {
        try {
            return request(10_000, "P2P group formation") {
                var result = group()
                while (result == null) { delay(200); result = group() }
                check(result.isGroupOwner) { "Miracast requires an autonomous P2P group owner" }
                result
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Do not issue another create while the first may still complete in the service.
            throw UncertainP2pGroupException(cause ?: failure)
        }
    }
    private suspend fun publish(group: WifiP2pGroup) {
        check(negotiationMode || group.isGroupOwner)
        if (negotiationMode) {
            val identity = "${group.`interface`}/${group.networkName}" to group.owner?.deviceAddress.orEmpty()
            // A negotiated GO can accept more sources in the same group. Only a GC is
            // tied to its remote owner; opening another group would break that stream.
            val busy = p2pGroupBlocksAdditionalSources(group.isGroupOwner)
            val availabilityChanged = negotiatedBusy != busy
            negotiatedBusy = busy
            if (negotiatedIdentity != identity) {
                groupEpoch++
                negotiatedIdentity = identity
                ownsGroup = true
                emptyClients = 0
                discoveryRunning = false
                goIntent?.connectionFinished()
                log.write("XCastMiracast", "Negotiated P2P group formed: isOwner=${group.isGroupOwner} interface=${group.`interface`}", null)
            }
            if (availabilityChanged) setWfd(true, advertisedAvailable)
        }
        // A client group can precede DHCP completion. Let the next observation publish it.
        val network = NetworkInterface.getByName(group.`interface`) ?: return
        val address = network.inetAddresses.toList().filterIsInstance<Inet4Address>().singleOrNull()
            ?: return
        val ownerAddress = if (group.isGroupOwner) null else {
            val info = connectionInfo()
            if (!info.groupFormed || info.isGroupOwner) return
            info.groupOwnerAddress as? Inet4Address ?: return
        }
        val peers = sourceDevices(group).map { device ->
            val info = runCatching { device.javaClass.getMethod("getWfdInfo").invoke(device) }.getOrNull()
                ?: runCatching { device.javaClass.getField("wfdInfo").get(device) }.getOrNull()
            val port = info?.let { runCatching { it.javaClass.getMethod("getControlPort").invoke(it) as Int }.getOrNull() }
            val sourceMac = runCatching { device.javaClass.getDeclaredField("srcAddress").apply { isAccessible = true }.get(device) as? String }.getOrNull()
            P2pPeer(device.deviceAddress, sourceMac?.takeIf { it.matches(Regex("(?i)([0-9a-f]{2}:){5}[0-9a-f]{2}")) },
                device.deviceName.ifBlank { "Miracast" }, port?.takeIf { it in 1..65535 } ?: 7236)
        }.sortedBy { it.address }
        val previous = mutableState.value.group
        if (peers.isEmpty() && previous?.peers?.isNotEmpty() == true && previous.interfaceName == group.`interface`) {
            if (++emptyClients < 2) return
        } else emptyClients = 0
        val prefix = network.interfaceAddresses.firstOrNull { it.address == address }?.networkPrefixLength?.toInt()
        val now = System.nanoTime() / 1_000_000
        val observedAt = connectionObservedAtMs?.takeIf { now - it in 0..1000 }
        val key = P2pGroupKey(groupEpoch, group.`interface`, address)
        mutableState.value = mutableState.value.copy(group = P2pGroup(group.`interface`, address,
            peerObservations.observe(key, peers, now, observedAt), groupEpoch, prefix, group.isGroupOwner, ownerAddress))
    }

    private fun sourceDevices(group: WifiP2pGroup): List<WifiP2pDevice> =
        p2pSourceDevices(group.isGroupOwner, group.owner, group.clientList)

    private suspend fun connectionInfo(): WifiP2pInfo = request(3000, "P2P connection info") {
        val token = generation
        suspendCancellableCoroutine { continuation ->
            manager.requestConnectionInfo(requireNotNull(channel)) { info ->
                if (token == generation && continuation.isActive) continuation.resume(info)
            }
        }
    }
    override suspend fun available(value: Boolean) = withContext(Dispatchers.Main.immediate) {
        operations.withLock {
            advertisedAvailable = value
            if (channel != null && wfdEnabled) setWfd(true, value)
        }
    }

    override suspend fun applyPendingChannelIfIdle(): Boolean = withContext(Dispatchers.Main.immediate) {
        operations.withLock {
            if (channel == null || !ownsGroup || negotiationMode || mutableState.value.failure != null) return@withLock false
            observeWifi()
            if (!channelTracker.pending(SystemClock.elapsedRealtime())) return@withLock false
            // A deferred attempt is advertised again by the next poll, including when an invitation ends.
            mutableState.value = mutableState.value.copy(pendingChannelChange = false)
            val selection = requireNotNull(channelTracker.latest)
            try {
                var ready: WifiP2pGroup? = null
                val changed = rebuildIdleP2pGroup(::isPhysicallyIdle, { setWfd(true, it) }, advertisedAvailable) {
                    log.write("XCastMiracast", "Replacing idle P2P group for target=${selection.target}", null)
                    action { manager.removeGroup(requireNotNull(channel), it) }
                    request(5000, "P2P group removal") { while (group() != null) delay(100) }
                    ownsGroup = false
                    emptyClients = 0
                    mutableState.value = mutableState.value.copy(group = null)
                    ready = startReceiverGroup(selection)
                }
                ready?.let { publish(it) }
                changed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutableState.value = P2pState(failure = failure.message ?: "P2P channel change failed")
                throw failure
            }
        }
    }

    private suspend fun isPhysicallyIdle(): Boolean {
        val current = group() ?: return false
        if (!current.isGroupOwner || current.clientList.isNotEmpty()) return false
        return request(3000, "P2P invitations") {
            val token = generation
            suspendCancellableCoroutine { continuation ->
                manager.requestPeers(requireNotNull(channel)) { peers ->
                    if (token == generation && continuation.isActive) {
                        continuation.resume(peers.deviceList.none {
                            it.status == WifiP2pDevice.INVITED || it.status == WifiP2pDevice.CONNECTED
                        })
                    }
                }
            }
        }
    }
    private suspend fun setWfd(enabled: Boolean, available: Boolean) {
        val type = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo")
        val info = type.getConstructor().newInstance()
        val enable = type.methods.firstOrNull { it.name == "setEnabled" && it.parameterTypes.contentEquals(arrayOf(Boolean::class.javaPrimitiveType)) }
            ?: type.getMethod("setWfdEnabled", Boolean::class.javaPrimitiveType)
        enable.invoke(info, enabled)
        type.getMethod("setDeviceType", Int::class.javaPrimitiveType).invoke(info, 1)
        type.getMethod("setSessionAvailable", Boolean::class.javaPrimitiveType).invoke(info,
            available && !negotiatedBusy)
        type.getMethod("setControlPort", Int::class.javaPrimitiveType).invoke(info, 7236)
        type.getMethod("setMaxThroughput", Int::class.javaPrimitiveType).invoke(info, 200)
        action { com.echo.xcast.miracast.MiracastPlatformSupport.wfdSetter(manager, type).invoke(manager, channel, info, it) }
    }
    private suspend fun group(): WifiP2pGroup? = request(3000, "P2P group query") {
        val token = generation
        suspendCancellableCoroutine { continuation ->
            manager.requestGroupInfo(requireNotNull(channel)) { if (token == generation && continuation.isActive) continuation.resume(it) }
        }
    }
    private suspend fun action(
        completed: (Boolean) -> Unit = {},
        invoke: (WifiP2pManager.ActionListener) -> Unit,
    ) = request(5000, "P2P action") {
        val token = generation
        suspendCancellableCoroutine { continuation ->
            invoke(object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    if (token != generation) return
                    completed(true)
                    if (continuation.isActive) continuation.resume(Unit)
                }
                override fun onFailure(reason: Int) {
                    if (token != generation) return
                    completed(false)
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("P2P action failed: $reason"))
                }
            })
        }
    }

    private class P2pRequestTimeout(label: String, cause: Throwable) : Exception("$label timed out", cause)

    private suspend fun <T> request(timeout: Long, label: String, block: suspend () -> T): T = try {
        withTimeout(timeout) { block() }
    } catch (failure: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw P2pRequestTimeout(label, failure)
    }
    override suspend fun remove(peer: P2pPeer) = withContext(Dispatchers.Main.immediate) {
        operations.withLock { removeLocked(peer) }
    }
    private suspend fun removeLocked(peer: P2pPeer) {
        if (Build.VERSION.SDK_INT >= 33 && channel != null) action { manager.removeClient(requireNotNull(channel), MacAddress.fromString(peer.address), it) }
    }
    override suspend fun removeIndividually(peer: P2pPeer): Boolean = withContext(Dispatchers.Main.immediate) {
        operations.withLock { removeIndividuallyLocked(peer) }
    }
    private suspend fun removeIndividuallyLocked(peer: P2pPeer): Boolean {
        if (channel == null) return true
        if (mutableState.value.group?.isGroupOwner == false) return false
        if (Build.VERSION.SDK_INT >= 33) { removeLocked(peer); return true }
        // Vendor builds may expose the system API before its public API-33 introduction.
        val method = manager.javaClass.methods.firstOrNull { it.name == "removeClient" && it.parameterTypes.size == 3 &&
            it.parameterTypes[0] == WifiP2pManager.Channel::class.java &&
            it.parameterTypes[2] == WifiP2pManager.ActionListener::class.java &&
            it.parameterTypes[1] == String::class.java } ?: return false
        action { listener -> method.invoke(manager, channel, peer.address, listener) }
        return true
    }
    override suspend fun releasePeer(peer: P2pPeer, group: P2pGroupKey, graceful: Boolean,
        canReset: Boolean, retiredPeers: Collection<P2pPeer>, name: String): P2pPeerRelease =
        withContext(Dispatchers.Main.immediate) {
            suspend fun queryLocked(): P2pGroup? {
                if (channel == null || !ownsGroup || mutableState.value.failure != null ||
                    mutableState.value.group?.key != group) return null
                val physical = this@AndroidP2pPlatform.group() ?: return null
                if (physical.`interface` != group.interfaceName) return null
                publish(physical)
                // publish debounces empty broadcasts; cleanup checks the actual queried list.
                return mutableState.value.group?.let { snapshot ->
                    snapshot.copy(peers = snapshot.peers.filter { candidate ->
                        sourceDevices(physical).any { it.deviceAddress == candidate.address }
                    })
                }
            }
            // Leave the mutex free between observations so departure/rejoin broadcasts are
            // published immediately. Every mutation rechecks identity under the same lock.
            val result = releaseP2pPeer(peer, group, graceful,
                query = { operations.withLock { queryLocked() } },
                remove = {
                    operations.withLock {
                        val latest = queryLocked()
                        if (latest == null || !latest.isCurrentPeer(group, peer) ||
                            latest.peers.none { it.address == peer.address }) false
                        else if (negotiationMode && canReset && latest.canResetAfter(group, peer, retiredPeers)) false
                        else removeIndividuallyLocked(peer)
                    }
                },
                reset = {
                    operations.withLock {
                        if (!canReset) false else rebuildIdleP2pGroup(
                            isIdle = {
                                val latest = queryLocked()
                                latest != null && latest.canResetAfter(group, peer, retiredPeers) &&
                                    noPendingInvitations(retiredPeers.map { it.address }.toSet())
                            },
                            advertise = { setWfd(true, it) }, available = advertisedAvailable,
                            replace = {
                                if (negotiationMode) {
                                    restartNegotiation()
                                } else { stopLocked(); startLocked(name) }
                            },
                        )
                    }
                })
            // Intent 0 can still win GO negotiation. Retire its empty group after departure,
            // so this fallback does not turn into a permanent autonomous receiver again.
            if (result == P2pPeerRelease.DEPARTED) operations.withLock {
                if (negotiationMode && canReset && rebuildIdleP2pGroup(
                    isIdle = { queryLocked()?.peers?.isEmpty() == true && noPendingInvitations(emptySet()) },
                    advertise = { setWfd(true, it) }, available = advertisedAvailable,
                    replace = { restartNegotiation() },
                )) return@withContext P2pPeerRelease.REBUILT
            }
            result
        }

    private suspend fun noPendingInvitations(retiredAddresses: Set<String>): Boolean =
        request(3000, "P2P cleanup invitations") {
            val token = generation
            suspendCancellableCoroutine { continuation ->
                manager.requestPeers(requireNotNull(channel)) { peers ->
                    if (token == generation && continuation.isActive) continuation.resume(peers.deviceList.none {
                        it.status == WifiP2pDevice.INVITED ||
                            it.status == WifiP2pDevice.CONNECTED && it.deviceAddress !in retiredAddresses
                    })
                }
            }
        }
    override suspend fun stop() = withContext(NonCancellable + Dispatchers.Main.immediate) {
        operations.withLock { stopLocked() }
    }
    private suspend fun stopLocked() {
        emptyClients = 0
        connectionObservedAtMs = null; broadcastGroup = null; refreshJob = null
        scope?.cancel(); scope = null
        receiver?.let { context.unregisterReceiver(it) }; receiver = null
        if (channel != null) {
            goIntent?.close(); goIntent = null
            if (negotiationMode) runCatching { action { manager.stopPeerDiscovery(requireNotNull(channel), it) } }
            if (wfdEnabled) runCatching { setWfd(false, false) }
            if (createPending || negotiationMode) runCatching { action { manager.cancelConnect(requireNotNull(channel), it) } }
            if (ownsGroup) runCatching { action { manager.removeGroup(requireNotNull(channel), it) } }
            // Channel.close became public in API 27; the vendor API 26 channel may expose it.
            channel?.let { active ->
                val close = active.javaClass.methods.firstOrNull { it.name == "close" && it.parameterCount == 0 }
                if (close != null) runCatching { close.invoke(active) }
                else runCatching {
                    val async = active.javaClass.getDeclaredField("mAsyncChannel").apply { isAccessible = true }.get(active)
                    async.javaClass.getMethod("disconnect").invoke(async)
                }
            }; channel = null
        }
        generation++
        negotiationMode = false; negotiatedIdentity = null; negotiatedBusy = false; discoveryRunning = false; nextDiscoveryAtMs = 0
        ownsGroup = false; createPending = false; wfdEnabled = false; mutableState.value = P2pState()
    }
}
