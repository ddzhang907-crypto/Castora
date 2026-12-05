package app.castora.core

import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class Receiver(
    adapters: List<ProtocolAdapter> = emptyList(),
    private val sessionLimit: Int = 1,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val adapters = adapters.associateBy { it.protocol }
    private val stoppedProtocols = Collections.unmodifiableMap(this.adapters.keys.associateWith { ListenerState.Stopped })
    private val lock = Any()
    private val entries = linkedMapOf<SessionId, Entry>()
    private var current: Run? = null
    private var audio: SessionId? = null
    private var lastEnded: SessionEnd? = null
    private val snapshot = MutableStateFlow(ReceiverState(protocols = stoppedProtocols))
    val state = snapshot.asStateFlow()

    init {
        require(sessionLimit > 0)
        require(this.adapters.size == adapters.size) { "Only one listener per protocol is supported" }
    }

    private inner class Run(val enabled: Set<CastProtocol>) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + dispatcher)
        val stopped = CompletableDeferred<Unit>()
        val protocols = adapters.keys.associateWith { if (it in enabled) ListenerState.Starting else ListenerState.Stopped }.toMutableMap()
        val listeners = mutableListOf<Job>()
        var stopping: Job? = null
        var unreleasedSlots = 0
    }

    private inner class Entry(
        val run: Run, val key: String, var session: Session, val transport: ProtocolSession, val connectTimeoutMs: Long,
    ) {
        val id = session.id
        val work = SupervisorJob(run.job)
        val scope = CoroutineScope(work + dispatcher)
        val connected = CompletableDeferred<Unit>(work)
        val ended = CompletableDeferred<SessionEnd>(run.job)
        var lastSequence = 0L
        var commandInFlight = false
        var closing: Job? = null
    }

    /** Starts one generation. Readiness is reported by individual listeners. */
    fun start(protocols: Set<CastProtocol> = adapters.keys): Boolean {
        val run = synchronized(lock) {
            current?.let { return it.stopping == null && it.enabled == protocols }
            if (protocols.isEmpty() || !adapters.keys.containsAll(protocols)) return false
            val run = Run(protocols.toSet())
            current = run
            lastEnded = null
            run.job.invokeOnCompletion {
                synchronized(lock) {
                    current = null
                    publish()
                }
                run.stopped.complete(Unit)
            }
            for ((protocol, adapter) in adapters) {
                if (protocol !in run.enabled) continue
                val input = Input(run, protocol)
                run.listeners += run.scope.launch(start = CoroutineStart.LAZY) {
                    if (synchronized(lock) { run.stopping != null }) return@launch
                    try {
                        coroutineScope { adapter.listen(input) }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        // Returning early and throwing both retire this listener until the next start.
                    } finally {
                        synchronized(lock) {
                            if (current === run && run.stopping == null) {
                                run.protocols[protocol] = ListenerState.Failed
                                publish()
                            }
                        }
                    }
                }
            }
            publish()
            run
        }
        run.listeners.forEach { it.start() }
        return true
    }

    /** All callers join the same shutdown, even if one caller stops waiting. */
    suspend fun stop() {
        val (shutdown, stopped) = synchronized(lock) {
            val run = current ?: return
            run.stopping?.let { return@synchronized it to run.stopped }
            val releases = entries.values.map { closeLocked(it, EndReason.ReceiverStopped) }
            val job = run.scope.launch(start = CoroutineStart.LAZY) {
                run.listeners.forEach { it.cancel() }
                releases.forEach { it.start() }
                releases.joinAll()
                run.listeners.joinAll()
                run.job.complete()
            }
            run.stopping = job
            publish()
            job to run.stopped
        }
        shutdown.start()
        stopped.await()
    }

    private inner class Input(val run: Run, val protocol: CastProtocol) : ReceiverInput {
        override fun interrupted() = synchronized(lock) {
            if (current === run && run.stopping == null && run.protocols[protocol] == ListenerState.Listening) {
                run.protocols[protocol] = ListenerState.Starting
                publish()
            }
        }
        override fun ready() = synchronized(lock) {
            if (current === run && run.stopping == null && run.protocols[protocol] == ListenerState.Starting) {
                run.protocols[protocol] = ListenerState.Listening
                publish()
            }
        }

        override fun admit(offer: SessionOffer, transport: ProtocolSession): Admission {
            val (admission, worker) = synchronized(lock) {
                if (current !== run || run.stopping != null || run.protocols[protocol] != ListenerState.Listening) {
                    return Admission.Denied.NotListening
                }
                if (entries.values.any { it.session.protocol == protocol && it.key == offer.key }) {
                    return Admission.Denied.Duplicate
                }
                if (entries.size + run.unreleasedSlots >= sessionLimit) return Admission.Denied.AtCapacity
                val id = SessionId(UUID.randomUUID())
                val commands = Collections.unmodifiableSet(offer.commands.toMutableSet())
                val entry = Entry(run, offer.key, Session(id, protocol, offer.content, offer.hasAudio, commands), transport, offer.connectTimeoutMs)
                val worker = entry.scope.launch(start = CoroutineStart.LAZY) { runSession(entry) }
                entries[id] = entry
                publish()
                Admission.Accepted(id, entry.ended, this@Receiver) to worker
            }
            worker.start()
            return admission
        }
    }

    private suspend fun runSession(entry: Entry) {
        if (synchronized(lock) { entry.closing != null }) return
        val reason = try {
            coroutineScope {
                val deadline = launch {
                    if (withTimeoutOrNull(entry.connectTimeoutMs) { entry.connected.await() } == null) {
                        finish(entry, EndReason.ConnectionTimedOut)
                    }
                }
                try {
                    val id = entry.id
                    entry.transport.run { sequence, event -> report(id, sequence, event) }
                } finally {
                    deadline.cancel()
                }
            }
            EndReason.RemoteEnded
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            EndReason.TransportFailed
        }
        finish(entry, reason)
    }

    private fun report(id: SessionId, sequence: Long, event: SessionEvent): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return false
        val session = entry.session
        if (entry.closing != null || sequence <= entry.lastSequence) return false
        entry.lastSequence = sequence
        entry.session = when (event) {
            SessionEvent.Connected -> {
                if (session.phase != SessionPhase.Connecting) return false
                entry.connected.complete(Unit)
                session.copy(phase = SessionPhase.Active)
            }
            is SessionEvent.Playback -> {
                if (session.phase != SessionPhase.Active) return false
                session.copy(playback = event.state)
            }
            is SessionEvent.Controls -> {
                if (session.phase != SessionPhase.Active) return false
                session.copy(commands = Collections.unmodifiableSet(event.available.toMutableSet()))
            }
        }
        publish()
        true
    }

    suspend fun control(id: SessionId, command: SessionCommand, positionMs: Long? = null): ControlResult {
        if ((command == SessionCommand.Seek) != (positionMs != null) || (positionMs != null && positionMs < 0)) return ControlResult.Rejected
        val task = synchronized(lock) {
            val entry = entries[id] ?: return ControlResult.NoSession
            if (entry.session.phase != SessionPhase.Active) return ControlResult.NotActive
            if (command !in entry.session.commands) return ControlResult.Unsupported
            if (entry.commandInFlight) return ControlResult.Busy
            entry.commandInFlight = true
            entry.scope.async(start = CoroutineStart.LAZY) {
                if (synchronized(lock) { entry.closing != null }) return@async ControlResult.NotActive
                try {
                    when (withTimeoutOrNull(IO_TIMEOUT_MS) { entry.transport.control(command, positionMs) }) {
                        true -> ControlResult.Accepted
                        false -> ControlResult.Rejected
                        null -> ControlResult.TimedOut
                    }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    ControlResult.Failed
                }
            }.also { it.invokeOnCompletion { synchronized(lock) { entry.commandInFlight = false } } }
        }
        return try {
            task.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            ControlResult.NotActive
        } finally {
            task.cancel()
        }
    }

    fun selectMainAudio(id: SessionId): Boolean = synchronized(lock) {
        val session = entries[id]?.session ?: return false
        if (!session.hasAudio || session.phase != SessionPhase.Active) return false
        audio = id
        publish()
        true
    }

    suspend fun end(id: SessionId) {
        val entry = synchronized(lock) { entries[id] } ?: return
        finish(entry, EndReason.LocalEnded)?.join()
    }

    private fun finish(entry: Entry, reason: EndReason): Job? {
        val job = synchronized(lock) {
            if (entries[entry.id] !== entry) return null
            if (reason == EndReason.ConnectionTimedOut && entry.session.phase != SessionPhase.Connecting) return null
            closeLocked(entry, reason).also { publish() }
        }
        job.start()
        return job
    }

    // Cleanup is a sibling of session work so it can join every callback and command before releasing the transport.
    private fun closeLocked(entry: Entry, reason: EndReason): Job {
        entry.closing?.let { return it }
        entry.session = entry.session.copy(phase = SessionPhase.Closing)
        val job = entry.run.scope.launch(start = CoroutineStart.LAZY) {
            entry.work.cancelAndJoin()
            val release = try {
                val closed = withTimeoutOrNull(IO_TIMEOUT_MS) { entry.transport.close() }
                if (closed == null) ReleaseResult.TimedOut else ReleaseResult.Released
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                ReleaseResult.Failed
            }
            val end = SessionEnd(entry.id, reason, release)
            synchronized(lock) {
                entries.remove(entry.id)
                if (release != ReleaseResult.Released) entry.run.unreleasedSlots++
                lastEnded = end
                publish()
            }
            entry.ended.complete(end)
        }
        entry.closing = job
        return job
    }

    private fun publish() {
        val run = current
        val phase = when {
            run == null -> ReceiverPhase.Stopped
            run.stopping != null -> ReceiverPhase.Stopping
            else -> ReceiverPhase.Running
        }
        val sessions = entries.values.map { it.session }
        val eligible = sessions.filter { it.phase == SessionPhase.Active && it.hasAudio }
        if (eligible.none { it.id == audio }) audio = eligible.firstOrNull()?.id
        val available = if (run != null && phase == ReceiverPhase.Running && ListenerState.Listening in run.protocols.values) {
            sessionLimit - entries.size - run.unreleasedSlots
        } else 0
        val protocols = if (run == null) stoppedProtocols else Collections.unmodifiableMap(run.protocols.toMap())
        snapshot.value = ReceiverState(phase, protocols, Collections.unmodifiableList(sessions), audio, lastEnded, available)
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS = 30_000L
        const val IO_TIMEOUT_MS = 5_000L
    }
}
