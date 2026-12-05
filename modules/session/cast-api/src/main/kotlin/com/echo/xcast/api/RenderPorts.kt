package com.echo.xcast.api

/** Descriptions only. Resource owners and native pointers never travel in snapshots. */
sealed interface MediaInput {
    /** null uses host policy; a non-null handle pins DNS and sockets for this content. */
    data class Url(val uri: String, val networkHandle: Long? = null) : MediaInput
    data class ContainerStream(val resource: MediaResourceId, val containerMime: String,
        val protectedContent: Boolean = false, val videoLimit: VideoFormatLimit = VideoFormatLimit()) : MediaInput
    data class SampleStream(val resource: MediaResourceId, val tracks: List<MediaTrack>,
        val delivery: SampleDelivery = SampleDelivery.SCHEDULED,
        val audioBuffering: AudioBuffering = AudioBuffering.CONTINUITY,
        /** Both tracks have a common source PTS origin. Allows a bounded video-only correction. */
        val boundedAvSync: Boolean = false,
        /** Complete CSD is already known; prepare the decoder before the first picture arrives. */
        val prepareVideoOnFormat: Boolean = false,
        val timebase: SampleTimebase = SampleTimebase.INDEPENDENT) : MediaInput
    data class Image(val resource: MediaResourceId) : MediaInput
    /** A backend owns transport, decode and synchronization; snapshots contain only a resource key. */
    data class ManagedStream(val resource: MediaResourceId, val backendKey: String) : MediaInput {
        init { require(resource.value.isNotBlank() && backendKey.isNotBlank()) }
    }
}

enum class SampleDelivery { SCHEDULED, IMMEDIATE }

/** Negotiated input bounds, supplied by the protocol; playback never reads receiver settings. */
data class VideoFormatLimit(val width: Int = 1920, val height: Int = 1080,
    val mimes: Set<String> = setOf("video/avc"), val fps: Int = 60) {
    fun accepts(track: MediaTrack) = track.mimeType in mimes && track.width > 0 && track.height > 0 &&
        maxOf(track.width, track.height) <= maxOf(width, height) && minOf(track.width, track.height) <= minOf(width, height) &&
        track.frameRate in 0..fps
}

/** INTERACTIVE may skip sustained PCM backlog to keep live sound current.
 * BURST_TOLERANT preserves short live-network bursts within a bounded age, without a fixed startup wait.
 * CONTINUITY preserves existing music/batched-source buffering. None implies an A/V clock. */
enum class AudioBuffering { CONTINUITY, INTERACTIVE, ULTRA_LOW_LATENCY, BURST_TOLERANT }

@JvmInline value class MediaResourceId(val value: String)
data class MediaTrack(
    val mimeType: String,
    val clockRate: Int,
    val id: Long = 1,
    val formatGeneration: Long = 1,
    val sampleRate: Int = 0,
    val channels: Int = 0,
    val bitDepth: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val codecSpecificData: List<CodecConfig> = emptyList(),
    val frameRate: Int = 0,
) {
    init {
        require(mimeType.isNotBlank() && clockRate > 0 && id > 0 && formatGeneration > 0)
        require(listOf(sampleRate, channels, bitDepth, width, height).all { it >= 0 })
        require(frameRate in 0..240)
    }
}
data class LyricCue(val startMs: Long, val text: String)
data class MediaMetadata(val title: String = "", val artist: String = "",
    val artwork: MediaInput? = null, val lyrics: List<LyricCue> = emptyList(), val album: String = "",
    /** Sender's current line: display immediately, without inventing timed cues.
     * null selects timed lyrics; an empty string explicitly clears the live line. */
    val liveLyric: String? = null)

data class RenderCapabilities(val timeline: Boolean = false, val pause: Boolean = false,
    val seek: Boolean = false, val audio: Boolean = false, val mirrorSync: Boolean = false) {
    companion object {
        val VIDEO = RenderCapabilities(timeline = true, pause = true, seek = true, audio = true)
        val IMAGE = RenderCapabilities()
        val LIVE = RenderCapabilities(audio = true)
    }
}

enum class PresentationState { PREPARING, READY, PRESENTING, BUFFERING, STOPPED, ENDED, ERROR }

/** One content instance. Optional controls are capabilities, not no-op implementations. */
interface RenderSession : MediaPresentationPort {
    /** Installed before load; actual formats are admitted before decoder allocation, also on changes. */
    fun setVideoAdmission(admission: VideoAdmission) = Unit
    /** Callback may run on a worker, only after decoder resources have been released. */
    fun closeWhenReleased(released: () -> Unit) { try { close() } finally { released() } }
    /** Presentation-only update; must not reload media or alter the playback clock. */
    fun updateMetadata(version: Long, metadata: MediaMetadata) = Unit
    fun observeProtocol(version: Long, observation: ProtocolPlayback) = Unit
    val capabilities: RenderCapabilities
    val timeline: TimelineControl?
    val audio: AudioControl?
    val mirrorPlayback: MirrorPlaybackControl? get() = null
}

data class VideoResourceDemand(val mime: String, val width: Int, val height: Int, val frameRate: Int = 0) {
    init { require(mime.startsWith("video/") && width > 0 && height > 0 && frameRate in 0..240) }
}

fun interface VideoAdmission {
    fun admit(demand: VideoResourceDemand)
    companion object { val NONE = VideoAdmission { } }
}

interface RenderFactory {
    fun warmup(hint: RenderPreparationHint): IdleRenderPreparation? = null
    fun supportsPreparation(hint: RenderPreparationHint): Boolean = false
    fun prepare(sessionId: SessionId, hint: RenderPreparationHint): RenderPreparation? = null
    /** Pure preflight; null rejects an input before replacing existing content. */
    fun capabilities(media: MediaItem): RenderCapabilities?
    /** Capacity preflight, serialized with create by the host; does not reserve resources. */
    fun canCreate(sessionId: SessionId, media: MediaItem): Boolean = true
    suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession
}

class RenderCapacityExceeded : IllegalStateException("Playback capacity reached; retry after another session closes")

/** Read-only admission hint, including resources still retiring. Only RenderFactory reserves them. */
data class RenderCapacity(val maxSessions: Int, val maxVideo: Int, val sessions: Int = 0, val video: Int = 0) {
    init {
        require(maxSessions > 0 && maxVideo in 0..maxSessions)
        require(sessions in 0..maxSessions && video in 0..minOf(sessions, maxVideo))
    }
    val videoAvailable get() = sessions < maxSessions && video < maxVideo
}

/** A backend reports its actual audio demand after per-session volume gating. */
fun interface AudioFocusPort {
    fun register(changed: (Boolean) -> Unit): AudioFocusLease
}

interface AudioFocusLease {
    fun update(needed: Boolean, retry: Boolean = false)
    fun close()
}
