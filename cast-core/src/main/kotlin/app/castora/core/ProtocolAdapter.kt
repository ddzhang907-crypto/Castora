package app.castora.core

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException

/** A listener owns discovery resources until cancellation. Returning ends this listener's admissions. */
interface ProtocolAdapter {
    val protocol: CastProtocol
    suspend fun listen(input: ReceiverInput)
}

interface ReceiverInput {
    /** Call only after the real listener is ready. Old listeners cannot admit after a restart. */
    fun ready()
    fun interrupted()

    /** Only Accepted transfers ownership. Defer expensive setup until the session's run block. */
    fun admit(offer: SessionOffer, transport: ProtocolSession): Admission
}

/** Rebind only the failed network listener. Its own finally block closes its media lease first. */
suspend fun ReceiverInput.recoverNetworkListener(bind: suspend () -> Unit) {
    var retry = 1000L
    while (true) {
        currentCoroutineContext().ensureActive()
        try { bind(); return } catch (failure: IOException) {
            currentCoroutineContext().ensureActive()
            interrupted()
            delay(retry)
            retry = (retry * 2).coerceAtMost(15000)
        }
    }
}

/** key identifies one live protocol attempt. A sender address or name is not a session key. */
data class SessionOffer(
    val key: String,
    val content: ContentKind,
    val hasAudio: Boolean,
    val commands: Set<SessionCommand> = emptySet(),
    val connectTimeoutMs: Long = Receiver.CONNECT_TIMEOUT_MS,
) {
    init { require(key.isNotBlank() && connectTimeoutMs in 1..180_000L) }
}

sealed interface Admission {
    class Accepted internal constructor(val id: SessionId, private val completion: Deferred<SessionEnd>, private val receiver: Receiver) : Admission {
        /** Delivers this session's result even if several sessions finish between state snapshots. */
        suspend fun awaitEnd(): SessionEnd = completion.await()
        suspend fun control(command: SessionCommand, positionMs: Long? = null) = receiver.control(id, command, positionMs)
        suspend fun end() = receiver.end(id)
    }
    enum class Denied : Admission { NotListening, Duplicate, AtCapacity }
}

interface ProtocolSession {
    /** Own child work here. Normal return means the peer ended; an exception means transport failure. */
    suspend fun run(events: SessionEvents)

    /** Called serially per session. True acknowledges dispatch; playback changes require a peer event. */
    suspend fun control(command: SessionCommand, positionMs: Long?): Boolean

    /** Called once for every admission, including cancellation before run. Must cooperate with cancellation. */
    suspend fun close()
}

fun interface SessionEvents {
    /** Use a positive, increasing sequence assigned at the source, before asynchronous delivery. */
    fun report(sequence: Long, event: SessionEvent): Boolean
}

sealed interface SessionEvent {
    data object Connected : SessionEvent
    data class Playback(val state: PlaybackState) : SessionEvent
    data class Controls(val available: Set<SessionCommand>) : SessionEvent
}
