package app.castora.core

import java.util.UUID

enum class CastProtocol { Dlna, AirPlay, XCast, Webcast, Miracast }
enum class ReceiverPhase { Stopped, Running, Stopping }
enum class ListenerState { Stopped, Starting, Listening, Failed }
enum class SessionPhase { Connecting, Active, Closing }
enum class ContentKind { Video, Audio, Image, Mirroring }
enum class PlaybackState { Buffering, Playing, Paused, Prepared, Ended, Failed }
enum class SessionCommand { Pause, Resume, Seek }
enum class ControlResult { Accepted, Unsupported, Rejected, Busy, NotActive, NoSession, TimedOut, Failed }
enum class EndReason { RemoteEnded, LocalEnded, ReceiverStopped, ConnectionTimedOut, TransportFailed }
enum class ReleaseResult { Released, Failed, TimedOut }

@JvmInline value class SessionId internal constructor(val value: UUID)

data class Session(
    val id: SessionId,
    val protocol: CastProtocol,
    val content: ContentKind,
    val hasAudio: Boolean,
    val commands: Set<SessionCommand>,
    val phase: SessionPhase = SessionPhase.Connecting,
    val playback: PlaybackState? = null,
)

data class SessionEnd(val id: SessionId, val reason: EndReason, val release: ReleaseResult)

enum class Reception { Unavailable, Inactive, Ready, Connecting, Active }

@ConsistentCopyVisibility
data class ReceiverState internal constructor(
    val phase: ReceiverPhase = ReceiverPhase.Stopped,
    val protocols: Map<CastProtocol, ListenerState> = emptyMap(),
    val sessions: List<Session> = emptyList(),
    val mainAudio: SessionId? = null,
    val lastEnded: SessionEnd? = null,
    val availableSlots: Int = 0,
) {
    val reception: Reception get() = when {
        protocols.isEmpty() -> Reception.Unavailable
        phase != ReceiverPhase.Running -> Reception.Inactive
        sessions.any { it.phase == SessionPhase.Active } -> Reception.Active
        sessions.any { it.phase == SessionPhase.Connecting } -> Reception.Connecting
        availableSlots > 0 -> Reception.Ready
        else -> Reception.Inactive
    }
}
