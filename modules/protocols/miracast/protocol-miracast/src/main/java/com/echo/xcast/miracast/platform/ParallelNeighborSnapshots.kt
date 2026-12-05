package com.echo.xcast.miracast.platform

import com.echo.xcast.common.LogSink
import com.echo.xcast.common.MonotonicClock
import com.echo.xcast.miracast.MiracastStartup
import java.io.File
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class ProcArpReader(private val file: File = File("/proc/net/arp")) : NeighborReader {
    override suspend fun read(): String = withContext(Dispatchers.IO) {
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024 + 1)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count < 0) break
                size += count
            }
            if (size == bytes.size) throw IOException("ARP table exceeds 64 KiB")
            String(bytes, 0, size, Charsets.US_ASCII)
        }
    }
}

internal fun interface NeighborMonitor {
    /** Signals invalidation only; partial events never become address candidates. */
    suspend fun watch(interfaceName: String, changed: suspend () -> Unit)
}

internal class ProcessNeighborMonitor(
    private val start: () -> Process = { ProcessBuilder("ip", "monitor", "neigh").redirectErrorStream(true).start() },
) : NeighborMonitor {
    override suspend fun watch(interfaceName: String, changed: suspend () -> Unit): Unit = withContext(Dispatchers.IO) {
        val process = start()
        try {
            coroutineScope {
                val output = async(Dispatchers.IO) {
                    try {
                        val line = StringBuilder()
                        process.inputStream.buffered().use { input ->
                            while (true) {
                                val byte = input.read()
                                if (byte < 0) throw IOException("Neighbor monitor ended")
                                if (byte == 10) {
                                    val fields = line.toString().trim().split(Regex("\\s+"))
                                    val dev = fields.indexOf("dev")
                                    val ip = fields.getOrNull(if (fields.firstOrNull() == "Deleted") 1 else 0)
                                    if (dev >= 0 && fields.getOrNull(dev + 1) == interfaceName &&
                                        ip?.let(NeighborTable::ipv4) != null) changed()
                                    line.setLength(0)
                                } else {
                                    if (line.length >= 4096) throw IOException("Neighbor event exceeds 4 KiB")
                                    line.append(byte.toChar())
                                }
                            }
                        }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        throw failure
                    }
                }
                try { output.await() } finally {
                    process.destroy()
                    runCatching { process.inputStream.close() }
                    output.cancel()
                }
            }
        } finally { process.destroy() }
    }
}

/**
 * One observer per live group, shared by its resolvers. ARP and full neighbor dumps race;
 * event notifications invalidate both and wake the readers without spawning another process.
 * Polling is suspended while every source is inside TCP/RTSP; the monitor remains attached.
 */
internal class ParallelNeighborSnapshots(
    private val neighborReader: NeighborReader = ProcessNeighborReader(),
    private val arpReader: NeighborReader = ProcArpReader(),
    private val monitor: NeighborMonitor = ProcessNeighborMonitor(),
    private val clock: MonotonicClock = MonotonicClock.SYSTEM,
    private val log: LogSink = LogSink.NONE,
) : NeighborSnapshots {
    private val mutex = Mutex()
    private val groups = mutableMapOf<P2pGroupKey, Observation>()

    override suspend fun <T> observe(key: P2pGroupKey, block: suspend () -> T): T {
        val context = currentCoroutineContext()
        val observation = mutex.withLock {
            groups.getOrPut(key) { Observation(key, CoroutineScope(context.minusKey(Job) + SupervisorJob())).also { it.start() } }
                .also { it.users++; it.searching(1) }
        }
        try { return block() } finally {
            withContext(NonCancellable) {
                val close = mutex.withLock {
                    observation.searching(-1)
                    if (--observation.users == 0) { groups.remove(key); true } else false
                }
                if (close) observation.scope.coroutineContext.job.cancelAndJoin()
            }
        }
    }

    private suspend fun observation(key: P2pGroupKey): Observation =
        mutex.withLock { checkNotNull(groups[key]) { "Address observation is not active" } }

    override suspend fun <T> connecting(key: P2pGroupKey, block: suspend () -> T): T {
        val observation = observation(key)
        observation.searching(-1)
        try { return block() } finally { observation.searching(1) }
    }

    override suspend fun read(key: P2pGroupKey): NeighborSnapshot = observation(key).read()

    override suspend fun awaitChange(key: P2pGroupKey, previous: NeighborSnapshot, timeoutMs: Long) {
        val observation = observation(key)
        withTimeoutOrNull(timeoutMs) { observation.latest.first { it != null && it.revision != previous.revision } }
    }

    private inner class Observation(val key: P2pGroupKey, val scope: CoroutineScope) {
        var users = 0 // guarded by the outer mutex
        private val lock = Any()
        private val active = MutableStateFlow(0)
        private val refresh = MutableStateFlow(0L)
        val latest = MutableStateFlow<NeighborSnapshot?>(null)
        private val startedAt = clock.nowMs()
        private var generation = 0L
        private var sequence = 0L
        private var revision = 0L
        private var neighbors: NeighborSnapshot? = null
        private var arp: NeighborSnapshot? = null

        fun searching(delta: Int) = synchronized(lock) {
            active.value += delta
            check(active.value >= 0)
            if (delta > 0) refresh.value++
        }

        fun start() {
            scope.launch { poll(arpSource = false) }
            scope.launch { poll(arpSource = true) }
            scope.launch {
                var nextEventReport = 0L
                var events = 0L
                try {
                    monitor.watch(key.interfaceName) {
                        val observedAt = clock.nowMs()
                        synchronized(lock) {
                            // Discard in-flight reads from before this event, including deletes.
                            generation++
                            neighbors = null; arp = null
                            latest.value = NeighborSnapshot(++sequence, emptyList(), successful = false,
                                readFinishedAtMs = clock.nowMs(), revision = ++revision)
                            refresh.value++
                        }
                        events++
                        if (observedAt >= nextEventReport) {
                            log.write("XCastMiracast", "Address event group=$key events=$events refresh=true", null)
                            nextEventReport = observedAt + 30_000
                        }
                    }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    log.write("XCastMiracast", "Neighbor monitor unavailable; polling continues: ${failure.message}", null)
                }
            }
        }

        suspend fun read(): NeighborSnapshot {
            val previous = synchronized(lock) {
                val cached = latest.value
                if (cached != null && clock.nowMs() - (cached.readFinishedAtMs ?: 0) < 100) return cached
                refresh.value++
                cached?.revision
            }
            return latest.first { it != null && it.revision != previous }!!
        }

        private suspend fun poll(arpSource: Boolean) {
            val failureCounts = mutableMapOf<String, Int>()
            val nextFailureReports = mutableMapOf<String, Long>()
            while (true) {
                active.first { it > 0 }
                val token = synchronized(lock) { generation to refresh.value }
                val begin = clock.nowMs()
                val result = try {
                    val text = withTimeout(if (arpSource) 500L else 1600L) {
                        (if (arpSource) arpReader else neighborReader).read()
                    }
                    val audit = linkedMapOf<String, Int>()
                    val unresolved = mutableListOf<String>()
                    val unresolvedIps = mutableSetOf<java.net.Inet4Address>()
                    val entries = if (arpSource) NeighborTable.parseArp(text, key.interfaceName)
                        else NeighborTable.parse(text, key.interfaceName, audit, unresolved, unresolvedIps)
                    NeighborSnapshot(0, entries, rawSummary = audit, unresolved = unresolved, unresolvedIps = unresolvedIps,
                        readStartedAtMs = begin, readFinishedAtMs = clock.nowMs())
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    val category = failure.javaClass.simpleName
                    failureCounts[category] = (failureCounts[category] ?: 0) + 1
                    val now = clock.nowMs()
                    if (now >= (nextFailureReports[category] ?: Long.MIN_VALUE)) {
                        log.write("XCastMiracast", "group=$key ${if (arpSource) "ARP" else "Neighbor"} snapshot unavailable " +
                            "category=$category failures=${failureCounts[category]} reason=${failure.message}", null)
                        nextFailureReports[category] = now + 30_000
                    }
                    NeighborSnapshot(0, emptyList(), successful = false,
                        readStartedAtMs = begin, readFinishedAtMs = clock.nowMs())
                }
                synchronized(lock) {
                    if (generation == token.first) {
                        if (arpSource) arp = result else { neighbors = result; sequence++ }
                        publish()
                    }
                }
                // The resolver logs the selected address; do not dump every observed neighbor.
                // Permission/platform failures disable this optional source until the next group.
                if (arpSource && !result.successful) return
                val interval = if (arpSource) {
                    if (clock.nowMs() - startedAt < 10_000) 50L else 250L
                } else MiracastStartup.pollInterval(clock.nowMs() - startedAt)
                withTimeoutOrNull(interval) { refresh.first { it != token.second } }
            }
        }

        /** Called under lock. Fresh ARP cannot hide a known conflict or failed/incomplete neighbor. */
        private fun publish() {
            val now = clock.nowMs()
            fun NeighborSnapshot.fresh() = now - (readFinishedAtMs ?: 0) < 100
            val neighbor = neighbors
            val fast = arp?.takeIf { it.successful && it.fresh() }
            val full = neighbor?.takeIf { it.successful && it.fresh() }
            val entries = full?.entries.orEmpty().toMutableList()
            val unresolvedIps = neighbor?.unresolvedIps.orEmpty()
            for (entry in fast?.entries.orEmpty()) {
                val known = neighbor?.entries.orEmpty().filter { it.ip == entry.ip }
                if (entry.ip in unresolvedIps || known.any { it.state in
                    setOf(NeighborState.FAILED, NeighborState.INCOMPLETE, NeighborState.UNKNOWN) }) continue
                // Keep conflicting MACs visible even when the older dump is no longer selectable.
                entries += known.filter { it.mac != entry.mac }
                if (entries.none { it.ip == entry.ip && it.mac == entry.mac }) entries += entry
            }
            latest.value = NeighborSnapshot(sequence, entries.distinct(), successful = full != null || fast != null,
                rawSummary = full?.rawSummary.orEmpty() + ("arpComplete" to fast?.entries.orEmpty().size),
                unresolved = neighbor?.unresolved.orEmpty(), readStartedAtMs = minOf(
                    full?.readStartedAtMs ?: now, fast?.readStartedAtMs ?: now),
                readFinishedAtMs = minOf(full?.readFinishedAtMs ?: now, fast?.readFinishedAtMs ?: now),
                revision = ++revision)
        }
    }
}
