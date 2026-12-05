package app.castora.receiver

import app.castora.core.Admission
import app.castora.core.CastProtocol
import app.castora.core.ContentKind
import app.castora.core.ProtocolSession
import app.castora.core.ReceiverInput
import app.castora.core.SessionCommand
import app.castora.core.SessionEvent
import app.castora.core.SessionEvents
import app.castora.core.SessionOffer
import app.castora.core.SessionId
import app.castora.core.PlaybackState as CorePlayback
import com.echo.xcast.api.*
import com.echo.xcast.api.SessionId as RenderId
import com.echo.xcast.ui.api.SessionSurfaceFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal data class MirrorTile(val id: SessionId, val renderId: RenderId, val title: String, val surfaces: SessionSurfaceFactory)
internal class ProtectedMirror(val renderer: RenderFactory, val surfaces: SessionSurfaceFactory)

/** Keeps the wire connection and its decoder together. Castora owns admission, main audio and termination. */
internal class MirrorAdapter(
    override val protocol: CastProtocol,
    private val wire: ProtocolAdapter,
    private val renderer: RenderFactory,
    private val surfaces: SessionSurfaceFactory,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val protectedMirror: ProtectedMirror? = null,
) : app.castora.core.ProtocolAdapter {
    // Protocol and renderer entry points are serialized on Main. Packet workers stay in their own backend.
    private val sources = mutableMapOf<SourceId, Stream>()
    private val visible = MutableStateFlow<List<MirrorTile>>(emptyList())
    val tiles = visible.asStateFlow()
    private var primary: SessionId? = null

    fun audioOwner(id: SessionId?) {
        if (primary == id) return
        primary = id
        sources.values.forEach { it.output?.audio?.setVolume(100, it.admission.id != id) }
        if (sources.isNotEmpty()) publish()
    }

    override suspend fun listen(input: ReceiverInput): Unit = withContext(main) {
        val sink = object : CommandSink {
            override suspend fun submit(command: CastCommand) = reject(RejectReason.INVALID_ARGUMENT)
            override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult =
                withContext(main) { receive(input, command, context) }
        }
        try {
            wire.start(sink)
            requireNotNull(wire.receiverState).collect { state ->
                if (state == ReceiverState.LISTENING) { input.ready(); publish() } else input.interrupted()
            }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            android.util.Log.w("CastoraMirror", "Listener failed for $protocol", failure)
            throw failure
        } finally {
            withContext(NonCancellable) { wire.stop() }
        }
    }

    private fun reject(reason: RejectReason) = CommandResult.Rejected(reason, reason.name)

    private suspend fun receive(input: ReceiverInput, command: CastCommand, context: RequestContext): CommandResult {
        if (command is CastCommand.BeginStartup) {
            if (sources.containsKey(context.source)) return reject(RejectReason.BUSY)
            val stream = Stream(context)
            val offer = SessionOffer(context.source.value, ContentKind.Mirroring, true)
            val timeout = command.request.timeoutPolicy?.totalTimeoutMs
            val admission = input.admit(if (timeout == null) offer else offer.copy(connectTimeoutMs = timeout.coerceIn(1, 180_000)), stream)
            if (admission !is Admission.Accepted) return reject(if (admission == Admission.Denied.AtCapacity) RejectReason.BUSY else RejectReason.NOT_RUNNING)
            stream.admission = admission
            sources[context.source] = stream
            return CommandResult.Accepted
        }
        val stream = sources[context.source] ?: return reject(RejectReason.EXPIRED)
        if (stream.context.startupId != context.startupId) return reject(RejectReason.EXPIRED)
        when (command) {
            is CastCommand.SetMedia -> {
                if (stream.opening || stream.output != null) return reject(RejectReason.BUSY)
                val secured = (command.media.input as? MediaInput.ContainerStream)?.protectedContent == true
                val chosen = if (secured) protectedMirror?.renderer else renderer
                if (chosen == null || chosen.capabilities(command.media) == null) return reject(RejectReason.UNSUPPORTED)
                stream.opening = true
                try {
                    stream.tileSurfaces = if (secured) checkNotNull(protectedMirror).surfaces else surfaces
                    stream.load(command.media, chosen)
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    android.util.Log.w("CastoraMirror", "Could not open mirror output", failure)
                    stream.done.completeExceptionally(failure)
                    return reject(RejectReason.FAILED)
                } finally { stream.opening = false }
            }
            is CastCommand.ObserveProtocol -> stream.observe(command)
            CastCommand.EndSession -> { stream.peerEnded = true; stream.done.complete(Unit) }
            is CastCommand.AbortStartup -> { stream.peerEnded = true; stream.done.completeExceptionally(IllegalStateException(command.detail)) }
            is CastCommand.StartupProgress -> Unit
            else -> return reject(RejectReason.UNSUPPORTED)
        }
        return CommandResult.Accepted
    }

    private fun publish() {
        val sessions = sources.values.mapNotNull { it.snapshot }.associateBy { it.id }
        wire.publish(CastSnapshot(running = true, protocols = mapOf(wire.id to (wire.receiverState?.value ?: ReceiverState.STARTING)),
            sessions = sessions, audioOwnerSessionId = primary?.let { RenderId(it.value.toString()) }))
        visible.value = sources.values.mapNotNull { s -> s.snapshot?.let { MirrorTile(s.admission.id, it.id, it.media.title, s.tileSurfaces) } }
    }

    private inner class Stream(val context: RequestContext) : ProtocolSession {
        lateinit var admission: Admission.Accepted
        val done = CompletableDeferred<Unit>()
        private val channel = CompletableDeferred<SessionEvents>()
        private var sequence = 0L
        var output: RenderSession? = null
        var tileSurfaces = surfaces
        var opening = false
        var snapshot: CastSession? = null
        var peerEnded = false

        override suspend fun run(events: SessionEvents) { channel.complete(events); done.await() }
        override suspend fun control(command: SessionCommand, positionMs: Long?) = false

        suspend fun observe(command: CastCommand.ObserveProtocol) {
            val current = snapshot ?: return
            val observation = command.observation
            if (command.mediaVersion != current.mediaVersion || observation.revision <= (current.protocolPlayback?.revision ?: -1)) return
            snapshot = current.copy(protocolPlayback = observation)
            if (observation.playback == PlaybackState.PAUSED) channel.await().report(++sequence, SessionEvent.Playback(CorePlayback.Paused))
            if (observation.playback == PlaybackState.PLAYING && current.presentation == PresentationState.PRESENTING)
                channel.await().report(++sequence, SessionEvent.Playback(CorePlayback.Playing))
            publish()
        }

        suspend fun load(media: MediaItem, chosen: RenderFactory) {
            val id = RenderId(admission.id.value.toString())
            val events = channel.await()
            val lease = chosen.create(id, media) { event ->
                withContext(main) {
                    if (sources[context.source] !== this@Stream || event.version != 1L) return@withContext
                    val state = when (event) {
                        is PlaybackEvent.FirstOutput -> if (event.kind == OutputKind.VIDEO) PlaybackState.PLAYING else return@withContext
                        is PlaybackEvent.Presented -> PlaybackState.PLAYING
                        is PlaybackEvent.Status -> event.playback
                        is PlaybackEvent.Failed -> PlaybackState.ERROR
                        is PlaybackEvent.Ended -> PlaybackState.ENDED
                        else -> return@withContext
                    }
                    val playback = when (state) {
                        PlaybackState.PLAYING -> CorePlayback.Playing
                        PlaybackState.BUFFERING, PlaybackState.PREPARING -> CorePlayback.Buffering
                        PlaybackState.READY -> CorePlayback.Prepared
                        PlaybackState.PAUSED -> CorePlayback.Paused
                        PlaybackState.ENDED, PlaybackState.STOPPED -> CorePlayback.Ended
                        PlaybackState.ERROR -> CorePlayback.Failed
                    }
                    events.report(++sequence, SessionEvent.Playback(playback))
                    val presentation = when (state) {
                        PlaybackState.PLAYING -> PresentationState.PRESENTING
                        PlaybackState.ERROR -> PresentationState.ERROR
                        PlaybackState.ENDED -> PresentationState.ENDED
                        else -> snapshot?.presentation ?: PresentationState.PREPARING
                    }
                    snapshot = snapshot?.copy(playback = state, presentation = presentation)
                    publish()
                    if (event is PlaybackEvent.Failed) done.completeExceptionally(IllegalStateException(event.detail))
                    if (event is PlaybackEvent.Ended) done.complete(Unit)
                }
            }
            if (sources[context.source] !== this || done.isCompleted) { lease.close(); error("Session retired") }
            output = lease
            snapshot = CastSession(id, wire.id, media, 1, source = context.source, sourceLabel = context.sourceLabel.orEmpty(), capabilities = lease.capabilities)
            events.report(++sequence, SessionEvent.Connected)
            events.report(++sequence, SessionEvent.Playback(CorePlayback.Buffering))
            lease.audio?.setVolume(100, admission.id != primary)
            publish()
            lease.load(media, 1)
        }

        override suspend fun close(): Unit = withContext(main) {
            // A rejected admission never transfers ownership. An accepted one can close before run starts.
            channel.cancel()
            if (sources.remove(context.source, this@Stream)) {
                val id = RenderId(admission.id.value.toString())
                val target = DisconnectTarget(id, SessionOwner(wire.id, context.source), context.startupId, snapshot)
                try {
                    val lease = output
                    output = null
                    publish()
                    if (lease != null) {
                        val released = CompletableDeferred<Unit>()
                        lease.closeWhenReleased { released.complete(Unit) }
                        released.await()
                    }
                } finally {
                    if (!peerEnded) wire.disconnect(target, DisconnectReason.LOCAL)
                }
            }
            Unit
        }
    }
}
