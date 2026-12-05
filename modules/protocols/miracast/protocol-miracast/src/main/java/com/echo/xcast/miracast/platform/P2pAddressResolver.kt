package com.echo.xcast.miracast.platform

import com.echo.xcast.common.LogSink
import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.MiracastStartup
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun interface NeighborReader { suspend fun read(): String }

internal interface NeighborSnapshots {
    suspend fun read(key: P2pGroupKey): NeighborSnapshot
    suspend fun awaitChange(key: P2pGroupKey, previous: NeighborSnapshot, timeoutMs: Long) { delay(timeoutMs) }
    suspend fun <T> observe(key: P2pGroupKey, block: suspend () -> T): T = block()
    suspend fun <T> connecting(key: P2pGroupKey, block: suspend () -> T): T = block()
}

internal fun interface NeighborWarmer {
    suspend fun warm(local: java.net.InetAddress, remote: java.net.InetAddress, port: Int)
}

internal object UdpNeighborWarmer : NeighborWarmer {
    override suspend fun warm(local: java.net.InetAddress, remote: java.net.InetAddress, port: Int) = withContext(Dispatchers.IO) {
        try {
            java.net.DatagramSocket(java.net.InetSocketAddress(local, 0)).use {
                it.send(java.net.DatagramPacket(byteArrayOf(0), 1, remote, port))
            }
        } catch (_: IOException) { /* Advisory only; TCP remains the readiness check. */ }
    }
}

/** Drain stdout while the child runs, so a full pipe cannot deadlock waitFor/exitValue. */
internal class ProcessNeighborReader(
    private val start: () -> Process = { ProcessBuilder("ip", "neigh", "show").redirectErrorStream(true).start() },
    private val timeoutMs: Long = 1500,
) : NeighborReader {
    override suspend fun read(): String = withContext(Dispatchers.IO) {
        val process = start()
        try {
            coroutineScope {
                val output = async(Dispatchers.IO) {
                    process.inputStream.use { input ->
                        val bytes = ByteArray(4096)
                        val collected = ByteArrayOutputStream()
                        while (true) {
                            val count = input.read(bytes)
                            if (count < 0) break
                            if (collected.size() + count > 64 * 1024) throw IOException("Neighbor output exceeds 64 KiB")
                            collected.write(bytes, 0, count)
                        }
                        collected.toString("US-ASCII")
                    }
                }
                try {
                    withTimeout(timeoutMs) {
                        while (runCatching { process.exitValue() }.isFailure) {
                            if (output.isCompleted) output.await()
                            delay(10)
                        }
                        val text = output.await()
                        if (process.exitValue() != 0) throw IOException("ip neigh exited ${process.exitValue()}")
                        text
                    }
                } finally {
                    process.destroy()
                    runCatching { process.inputStream.close() }
                    output.cancel()
                }
            }
        } finally { process.destroy() }
    }
}

/** Shared per receiver, but only sampled while sources are looking for an address. */
internal class SharedNeighborSnapshots(
    private val reader: NeighborReader,
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val log: LogSink = LogSink.NONE,
) : NeighborSnapshots {
    private val mutex = Mutex()
    private var group: P2pGroupKey? = null
    private var sampledAt = Long.MIN_VALUE
    private var snapshot: NeighborSnapshot? = null
    private var sequence = 0L
    private val failureCounts = mutableMapOf<String, Int>()
    private val nextFailureReports = mutableMapOf<String, Long>()

    override suspend fun read(key: P2pGroupKey): NeighborSnapshot = mutex.withLock {
        val cached = snapshot
        if (group == key && cached != null && clock.nowMs() - sampledAt < 100) return@withLock cached
        if (group != key) { failureCounts.clear(); nextFailureReports.clear() }
        val readStarted = clock.nowMs()
        val result = try {
            val audit = linkedMapOf<String, Int>()
            val unresolved = mutableListOf<String>()
            val entries = NeighborTable.parse(reader.read(), key.interfaceName, audit, unresolved)
            NeighborSnapshot(++sequence, entries, rawSummary = audit.toSortedMap(),
                readStartedAtMs = readStarted, readFinishedAtMs = clock.nowMs(), unresolved = unresolved)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            val category = failure.javaClass.simpleName
            failureCounts[category] = (failureCounts[category] ?: 0) + 1
            val now = clock.nowMs()
            if (now >= (nextFailureReports[category] ?: Long.MIN_VALUE)) {
                log.write("XCastMiracast", "group=$key Neighbor snapshot unavailable category=$category failures=${failureCounts[category]}", failure)
                nextFailureReports[category] = now + 30_000
            }
            NeighborSnapshot(++sequence, emptyList(), successful = false,
                readStartedAtMs = readStarted, readFinishedAtMs = clock.nowMs())
        }
        group = key; sampledAt = clock.nowMs(); snapshot = result
        result
    }
}

/** A lease protects both the IP and its neighbor MAC, including before TCP/RTSP is ready. */
internal class P2pAddressClaims {
    private val claims = mutableMapOf<String, IpCandidate>()
    @Synchronized fun available(owner: String, group: P2pGroupKey, entry: NeighborEntry): Boolean =
        claims.none { (other, candidate) -> other != owner && candidate.group == group &&
            (candidate.entry.ip == entry.ip || candidate.entry.mac == entry.mac) }

    @Synchronized fun acquire(owner: String, candidate: IpCandidate, stillValid: () -> Boolean): Boolean {
        if (!stillValid() || !available(owner, candidate.group, candidate.entry)) return false
        check(owner !in claims) { "Previous address lease must be released first" }
        claims[owner] = candidate
        return true
    }

    @Synchronized fun release(owner: String) { claims.remove(owner) }
}

/** Return a failure only when another IP is allowed; null finishes the entire source. */
internal class P2pAddressResolver(
    private val state: StateFlow<P2pState>,
    private val snapshots: NeighborSnapshots,
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val log: LogSink = LogSink.NONE,
    private val claims: P2pAddressClaims = P2pAddressClaims(),
    private val warmer: NeighborWarmer = UdpNeighborWarmer,
    private val dhcpReader: DhcpLeaseReader? = null,
    private val wallTimeSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val earlyExactIp: Boolean = false,
) {
    suspend fun connect(owner: String, initial: P2pGroup, deviceAddress: String, joinedAt: Long,
        startup: MiracastStartup = MiracastStartup(joinedAt, clock),
        attempt: suspend (IpCandidate, P2pPeer) -> Exception?) = coroutineScope {
        if (!initial.isGroupOwner) {
            connectGroupOwner(owner, initial, deviceAddress, startup, attempt)
            return@coroutineScope
        }
        val probing = dhcpReader?.let { reader -> launch { primeDhcpNeighbor(owner, initial.key, deviceAddress, startup, reader) } }
        try {
            snapshots.observe(initial.key) {
                resolve(owner, initial, deviceAddress, joinedAt, startup) { candidate, peer ->
                    probing?.cancel()
                    snapshots.connecting(initial.key) { attempt(candidate, peer) }
                }
            }
        } finally { probing?.cancel() }
    }

    /** In client mode Android supplies the GO address; a local DHCP lease table describes no peers. */
    private suspend fun connectGroupOwner(owner: String, initial: P2pGroup, deviceAddress: String,
        startup: MiracastStartup, attempt: suspend (IpCandidate, P2pPeer) -> Exception?) {
        startup.stage("resolver_started")
        while (true) {
            currentCoroutineContext().ensureActive()
            startup.remainingMs()
            val group = current(initial.key, deviceAddress)
            val peer = group.peers.single { it.address == deviceAddress }
            val ip = group.ownerAddress
            val mac = NeighborTable.mac(peer.interfaceAddress) ?: NeighborTable.mac(peer.address)
            if (!group.isGroupOwner && ip != null && mac != null && NeighborTable.rank(ip, group) == 0) {
                val candidate = IpCandidate(group.key, NeighborEntry(ip, mac, NeighborState.UNKNOWN), IpMatch.GROUP_OWNER)
                if (claims.acquire(owner, candidate) {
                    val live = state.value.takeIf { it.failure == null }?.group
                    live?.key == group.key && !live.isGroupOwner && live.ownerAddress == ip &&
                        live.peers.singleOrNull()?.address == deviceAddress
                }) {
                    try {
                        startup.stage("ip_ready")
                        startup.stage("ip_revalidated")
                        val failure = attempt(candidate, peer) ?: return
                        startup.failed(failure)
                    } finally { claims.release(owner) }
                    delay(minOf(startup.retryDelayMs(), startup.remainingMs()))
                    continue
                }
            }
            delay(minOf(100, startup.remainingMs()))
        }
    }

    private suspend fun resolve(owner: String, initial: P2pGroup, deviceAddress: String, joinedAt: Long,
        startup: MiracastStartup, attempt: suspend (IpCandidate, P2pPeer) -> Exception?) {
        startup.stage("resolver_started")
        val addressTrace = AddressWaitTrace(joinedAt, clock) { log.write("XCastMiracast", "source=$owner $it", null) }
        val evidence = NeighborEvidence(earlyExactIp)
        val attempts = mutableMapOf<Pair<java.net.Inet4Address, String>, Int>()
        val primed = mutableSetOf<Pair<java.net.Inet4Address, String>>()
        var nextCandidateLog = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            startup.remainingMs()
            val group = current(initial.key, deviceAddress)
            val readAt = clock.nowMs()
            startup.stage("neighbor_first_requested", readAt)
            val snapshot = readWithinDeadline(group.key, startup)
            val returnedAt = clock.nowMs()
            startup.stage("neighbor_first_returned", returnedAt)
            startup.neighborRead(returnedAt - readAt, snapshot.successful)
            val latest = current(initial.key, deviceAddress)
            val fallback = clock.nowMs() - joinedAt >= 30_000
            var decision: NeighborDecision? = null
            fun candidates(currentGroup: P2pGroup, observe: Boolean = false): List<IpCandidate> {
                val currentPeer = currentGroup.peers.single { it.address == deviceAddress }
                return evidence.candidates(snapshot, currentGroup, currentPeer, fallback,
                    diagnostic = if (observe) { value -> decision = value } else null) {
                    claims.available(owner, currentGroup.key, it)
                }
            }
            val choices = candidates(latest, observe = true)
            if ((snapshot.rawSummary["ipv4Rows"] ?: snapshot.entries.size) > 0) startup.stage("neighbor_ipv4_seen", returnedAt)
            val aliases = NeighborTable.aliases(latest.peers.single { it.address == deviceAddress })
            val peerSeen = snapshot.entries.any { entry -> aliases.any { it == entry.mac } }
            if (peerSeen) startup.stage("neighbor_peer_mac_seen", returnedAt)
            if ((decision?.matched ?: 0) > 0) startup.stage("neighbor_matched", returnedAt)
            if (choices.isNotEmpty()) startup.stage("neighbor_usable", returnedAt)
            addressTrace.record("scan:${snapshot.rawSummary}:${snapshot.unresolved}:${decision?.reasons}:$peerSeen") {
                "phase=scan snapshot=${snapshot.sequence} snapshotCallMs=${returnedAt - readAt} " +
                    "readerMs=${snapshot.readStartedAtMs?.let { start -> snapshot.readFinishedAtMs?.minus(start) }} " +
                    "snapshotAgeMs=${snapshot.readFinishedAtMs?.let { returnedAt - it }} " +
                    "raw=${snapshot.rawSummary} unresolved=${snapshot.unresolved} parsed=${snapshot.entries.size} exactPeerSeen=$peerSeen " +
                    "matched=${decision?.matched} usable=${choices.size} reasons=${decision?.reasons} details=${decision?.details}"
            }
            startup.report("waiting_address")
            // Rotate current, verified candidates; a new address may appear late on Windows.
            val candidate = choices.minByOrNull { attempts[it.identity] ?: 0 }
            if (candidate != null && claims.acquire(owner, candidate) {
                val verified = state.value.takeIf { it.failure == null }?.group
                verified?.key == initial.key && verified.peers.any { it.address == deviceAddress } &&
                    candidates(verified).any { it.identity == candidate.identity && it.match == candidate.match }
            }) {
                try {
                    val firstVisit = primed.add(candidate.identity)
                    val discoveredAt = clock.nowMs()
                    startup.stage("ip_ready", discoveredAt)
                    addressTrace.record("selected:${candidate.identity}") {
                        "phase=selected ip=${candidate.entry.ip.hostAddress} state=${candidate.entry.state} match=${candidate.match}"
                    }
                    startup.remainingMs()
                    val verified = current(initial.key, deviceAddress)
                    // Reuse a fresh snapshot; a slow scheduling/logging step may have expired it.
                    // Always recheck topology and ownership immediately before the connection.
                    val recheckAt = clock.nowMs()
                    val refreshed = readWithinDeadline(verified.key, startup)
                    startup.neighborRead(clock.nowMs() - recheckAt, refreshed.successful)
                    val live = current(initial.key, deviceAddress)
                    val peer = live.peers.single { it.address == deviceAddress }
                    var recheck: NeighborDecision? = null
                    if (evidence.candidates(refreshed, live, peer, fallback, diagnostic = { recheck = it }).none {
                        it.identity == candidate.identity && it.match == candidate.match
                    }) {
                        addressTrace.record("recheck:${recheck?.reasons}") { "phase=recheck_rejected ip=${candidate.entry.ip.hostAddress} reasons=${recheck?.reasons}" }
                        continue
                    }
                    startup.stage("ip_revalidated")
                    attempts[candidate.identity] = (attempts[candidate.identity] ?: 0) + 1
                    if (firstVisit || clock.nowMs() >= nextCandidateLog) {
                        log.write("XCastMiracast", "source=$owner trying IP=${candidate.entry.ip.hostAddress} match=${candidate.match} " +
                            "state=${candidate.entry.state} attempt=${attempts[candidate.identity]} fallback=$fallback", null)
                        nextCandidateLog = clock.nowMs() + 30_000
                    }
                    val failure = coroutineScope {
                        val warming = if (firstVisit && candidate.entry.state !in
                            setOf(NeighborState.REACHABLE, NeighborState.PERMANENT)) launch {
                            try { warmer.warm(live.localAddress, candidate.entry.ip, peer.rtspPort) }
                            catch (_: Exception) { currentCoroutineContext().ensureActive() }
                        } else null
                        try { attempt(candidate, peer) } finally { warming?.cancel() }
                    } ?: return
                    startup.failed(failure)
                } finally { claims.release(owner) }
                delay(minOf(startup.retryDelayMs(), startup.remainingMs()))
                continue
            }
            if (candidate != null) addressTrace.record("claim_rejected") { "phase=claim_rejected ip=${candidate.entry.ip.hostAddress}" }
            snapshots.awaitChange(group.key, snapshot,
                minOf(MiracastStartup.pollInterval(clock.nowMs() - joinedAt), startup.remainingMs()))
        }
    }

    private suspend fun readWithinDeadline(key: P2pGroupKey, startup: MiracastStartup): NeighborSnapshot =
        withTimeoutOrNull(startup.remainingMs()) { snapshots.read(key) }
            ?: throw SocketTimeoutException("Miracast address discovery exceeded startup deadline")

    private suspend fun primeDhcpNeighbor(owner: String, key: P2pGroupKey, address: String,
        startup: MiracastStartup, reader: DhcpLeaseReader) {
        val probed = mutableSetOf<java.net.Inet4Address>()
        var readable = false
        while (probed.size < 4) {
            currentCoroutineContext().ensureActive()
            current(key, address)
            val text = try { withTimeout(500) { reader.read() } } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                log.write("XCastMiracast", "source=$owner DHCP hints unavailable reason=${failure.javaClass.simpleName}; using neighbors", null)
                return
            }
            if (!readable) {
                readable = true
                startup.stage("dhcp_first_read")
            }
            // The file read can suspend across a departure, replacement group or changed aliases.
            val group = current(key, address)
            val peer = group.peers.single { it.address == address }
            for (entry in DhcpLeaseHints.matching(text, group, peer, wallTimeSeconds())) {
                if (entry.ip in probed || !claims.available(owner, key, entry)) continue
                currentCoroutineContext().ensureActive()
                probed += entry.ip
                startup.stage("dhcp_peer_lease_seen")
                log.write("XCastMiracast", "source=$owner DHCP neighbor probe ip=${entry.ip.hostAddress} mac=${entry.mac} " +
                    "match=EXACT elapsedMs=${clock.nowMs() - startup.startedAtMs} attempt=${probed.size} tcpRequiresNeighbor=true", null)
                try { withTimeout(250) { warmer.warm(group.localAddress, entry.ip, peer.rtspPort) } }
                catch (_: Exception) { currentCoroutineContext().ensureActive() }
            }
            delay(250)
        }
    }

    private fun current(key: P2pGroupKey, address: String): P2pGroup {
        val group = state.value.takeIf { it.failure == null }?.group
        if (group?.key != key || group.peers.none { it.address == address }) {
            throw CancellationException("P2P source or group retired")
        }
        return group
    }
}

/** Detailed snapshots are for slow address discovery; fast success is covered by startup summaries. */
internal class AddressWaitTrace(private val startedAt: Long, private val clock: MonotonicClock,
    private val diagnostic: (String) -> Unit) {
    private var previous: String? = null
    private var transitions = 0
    private var nextReport = startedAt + 1000
    fun record(state: String, detail: () -> String) {
        val changed = state != previous
        previous = state
        if (changed) transitions++
        val now = clock.nowMs()
        if (now < nextReport) return
        nextReport = now + 30_000
        diagnostic("IP wait tMs=${now - startedAt} transitions=$transitions ${detail()}")
    }
}
