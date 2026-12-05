package com.echo.xcast.api

@JvmInline value class ProtocolId(val value: String)
@JvmInline value class SessionId(val value: String)

/** Opaque protocol-local connection identity; never a display index. */
@JvmInline value class SourceId(val value: String) {
    companion object { val LOCAL = SourceId("local") }
}
data class SessionOwner(val protocol: ProtocolId, val source: SourceId)
enum class MediaKind { UNKNOWN, VIDEO, AUDIO, IMAGE, MIRROR }
data class MediaItem(
    val input: MediaInput,
    val title: String,
    val mimeType: String? = null,
    val metadata: String = "",
    val kind: MediaKind = kindFromMime(mimeType),
    val presentationMetadata: MediaMetadata = MediaMetadata(title = title),
    val initialPositionFraction: Double? = null,
    val initialPositionMs: Long? = null,
) {
    init {
        require(initialPositionFraction == null || initialPositionFraction.isFinite() && initialPositionFraction in 0.0..1.0)
        require(initialPositionMs == null || initialPositionMs >= 0)
        require(initialPositionMs == null || initialPositionFraction == null)
    }
    constructor(uri: String, title: String, mimeType: String? = null, metadata: String = "",
        kind: MediaKind = kindFromMime(mimeType)) : this(MediaInput.Url(uri), title, mimeType, metadata, kind)
    /** DLNA wire compatibility; non-URL inputs never invent a URI for a native handle. */
    val uri: String get() = (input as? MediaInput.Url)?.uri.orEmpty()
    companion object {
        fun kindFromMime(mime: String?) = when (mime?.substringBefore('/')?.lowercase()) {
            "video" -> MediaKind.VIDEO
            "audio" -> MediaKind.AUDIO
            "image" -> MediaKind.IMAGE
            else -> MediaKind.UNKNOWN
        }
    }
}
enum class PlaybackState { PREPARING, BUFFERING, READY, PLAYING, PAUSED, STOPPED, ENDED, ERROR }
enum class ReceiverState { STARTING, LISTENING, STOPPING, STOPPED, FAILED }
enum class CastError { PLAYBACK_FAILED, UNSUPPORTED_MEDIA, RECEIVER_FAILED }
enum class CommandOrigin { LOCAL_UI, REMOTE_PROTOCOL, SYSTEM }

/** Deadline is monotonic. An explicit session target never falls back to focus. */
data class RequestContext(
    val deadlineMs: Long = Long.MAX_VALUE,
    val source: SourceId = SourceId.LOCAL,
    val sessionId: SessionId? = null,
    val sourceLabel: String? = null,
    val controlEpoch: Long? = null,
    val sourceEpoch: Long? = null,
    val origin: CommandOrigin = CommandOrigin.LOCAL_UI,
    val mediaVersion: Long? = null,
    val trackVersion: Long? = null,
    val startupId: StartupId? = null,
)
data class RenderingState(val volume: Int = 100, val muted: Boolean = false)
/** A seek belongs to one media version. Completion is a renderer fact, not command acceptance. */
data class PlaybackSeek(val id: Long, val positionMs: Long, val resumeOnCompletion: Boolean,
    val completed: Boolean = false)
data class CastSession(
    val id: SessionId,
    val protocol: ProtocolId,
    val media: MediaItem,
    val mediaVersion: Long,
    val playback: PlaybackState = PlaybackState.PREPARING,
    val playWhenReady: Boolean = false,
    val positionMs: Long = 0,
    val durationMs: Long? = null,
    val error: String? = null, // Diagnostic only; UI uses errorCode.
    val seekable: Boolean = false,
    val source: SourceId = SourceId.LOCAL,
    val rendering: RenderingState = RenderingState(),
    val errorCode: CastError? = null,
    val sourceLabel: String = "",
    val capabilities: RenderCapabilities = RenderCapabilities.VIDEO,
    val presentation: PresentationState = PresentationState.PREPARING,
    val audioUnavailable: Boolean = false,
    val protocolPlayback: ProtocolPlayback? = null,
    val timelineObservation: TimelineObservation? = null,
    val seek: PlaybackSeek? = null,
    val mirrorPlayback: MirrorPlaybackState? = null,
) {
    val owner get() = SessionOwner(protocol, source)
}
/** One incoming route awaiting a decision. Deadline uses the receiver monotonic clock. */
data class CastConfirmation(val requestId: Long, val sessionId: SessionId, val owner: SessionOwner,
    val sourceLabel: String, val deadlineMs: Long)

data class CastSnapshot(
    val running: Boolean = false,
    val sessions: Map<SessionId, CastSession> = emptyMap(),
    val audioOwnerSessionId: SessionId? = null,
    val error: String? = null,
    val receiver: ReceiverState = if (running) ReceiverState.LISTENING else ReceiverState.STOPPED,
    val revision: Long = 0,
    val rendering: Map<SessionOwner, RenderingState> = emptyMap(),
    val controlEpoch: Long = 0,
    val protocols: Map<ProtocolId, ReceiverState> = emptyMap(),
    val sourceEpochs: Map<SessionOwner, Long> = emptyMap(),
    val startups: Map<SessionId, CastStartup> = emptyMap(),
    val pendingConfirmation: CastConfirmation? = null,
) {
    /** Stopped media stays addressable by its owner for queries/replay, but has no tile. */
    val visibleSessions get() = sessions.filterValues {
        it.playback != PlaybackState.STOPPED && it.id != pendingConfirmation?.sessionId
    }
    val visibleSessionIds get() = (startups.values.filter {
        it.showPreparation && it.sessionId != pendingConfirmation?.sessionId
    }.map { it.sessionId } + visibleSessions.keys).distinct()
    /** Audio owner convenience only. UI commands always capture their own explicit target. */
    val session get() = sessions[audioOwnerSessionId]
    val volume get() = session?.rendering?.volume ?: 100
    val muted get() = session?.rendering?.muted ?: false
    fun forOwner(owner: SessionOwner) = sessions.values.firstOrNull { it.owner == owner }
}
sealed interface CastCommand {
    data class BeginStartup(val request: StartupRequest) : CastCommand
    data class StartupProgress(val milestone: StartupMilestone, val occurredAtMs: Long) : CastCommand
    data class AbortStartup(val detail: String) : CastCommand
    data class SetMedia(val media: MediaItem) : CastCommand
    data class UpdateMetadata(val mediaVersion: Long, val metadata: MediaMetadata) : CastCommand
    data class ObserveProtocol(val mediaVersion: Long, val observation: ProtocolPlayback) : CastCommand
    data object Play : CastCommand
    data object Pause : CastCommand
    /** Ask the owning sender to advance; never seeks or completes the local player. */
    data class RequestNext(val seekId: Long? = null) : CastCommand
    data class SeekTo(val positionMs: Long, val resumeOnCompletion: Boolean = false) : CastCommand
    data object Stop : CastCommand
    data object EndSession : CastCommand
    data class SetVolume(val level: Int) : CastCommand
    data class SetMute(val muted: Boolean) : CastCommand
    data class SetMirrorPlaybackMode(val mode: MirrorPlaybackMode) : CastCommand
    data object ResetRendering : CastCommand
}
sealed interface CommandResult {
    data object Accepted : CommandResult
    data class Rejected(val reason: RejectReason, val detail: String) : CommandResult
}
enum class RejectReason { NOT_RUNNING, INVALID_STATE, INVALID_ARGUMENT, UNSUPPORTED, FAILED, EXPIRED, BUSY }

enum class DisconnectReason { REMOTE, LOCAL, RECEIVER_STOPPED, STARTUP_TIMEOUT, STARTUP_FAILED }
