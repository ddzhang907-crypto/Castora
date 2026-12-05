package com.echo.xcast.miracast.source

import kotlinx.coroutines.flow.StateFlow

enum class MediaSource { FIXTURE, PATTERN, SCREEN, RECORDING }
typealias AudioMode = com.echo.xcast.media.ts.AudioMode
enum class CaptureBackend { SYSTEM, PROJECTION }
data class DirectTarget(val localIp: String, val peerIp: String, val port: Int = 7236, val mtu: Int = 1500) {
    init { require(port in 1..65535 && mtu in 228..65535) }
}
enum class Stage { IDLE, DISCOVERING, CONNECTING, LISTENING, NEGOTIATING, SENDING, PAUSED, STOPPING, FAILED }

enum class VideoMode(val width: Int, val height: Int, val fps: Int, val cea: Int, val level: Int) {
    VGA60(640, 480, 60, 0, 31), HD30(1280, 720, 30, 5, 31),
    HD60(1280, 720, 60, 6, 32), FHD30(1920, 1080, 30, 7, 40), FHD60(1920, 1080, 60, 8, 42);
    val mask get() = 1L shl cea
}

data class SourceConfig(
    val source: MediaSource = MediaSource.FIXTURE,
    val video: VideoMode = VideoMode.HD30,
    val audio: AudioMode = AudioMode.AAC,
    val bitrate: Int = 4_000_000,
    val gopSeconds: Int = 2,
    val capture: CaptureBackend = CaptureBackend.SYSTEM,
    val faults: FaultPlan = FaultPlan(),
    val avcProfile: Int = 66,
    val avcLevel: Int = video.level,
    val recordingPath: String? = null,
    val timingPath: String? = null,
    val recordingMode: VideoMode? = null,
    val direct: DirectTarget? = null,
    val uibc: Boolean = false,
    val hdcp: Boolean = false,
    val rtcpDiagnostics: Boolean = false,
) {
    init {
        require(!hdcp || source != MediaSource.RECORDING) { "HDCP cannot rewrite raw TS replay" }
        require(bitrate in 250_000..30_000_000)
        require(gopSeconds in 1..30)
        require(avcProfile in setOf(66, 100) && avcLevel in listOf(31, 32, 40, 41, 42))
        require(source == MediaSource.RECORDING || avcProfile == 66) {
            "Live and fixture sources require the verified Baseline profile"
        }
        require(source != MediaSource.FIXTURE || video == VideoMode.HD30) { "Bundled fixture is 720p30" }
        require(source != MediaSource.FIXTURE || audio != AudioMode.LPCM) { "Use pattern/screen for LPCM" }
        require(source != MediaSource.RECORDING || !faults.omitParameterSets && faults.timestampJumpAtMs == 0L && faults.audioGapDurationMs == 0) {
            "Raw TS replay cannot rewrite parameter sets, timestamps or audio payload"
        }
        require(direct == null || faults.groupDisconnectAtMs == 0L) { "Direct IP does not own a P2P group" }
    }
}

data class SourcePeer(val address: String, val name: String, val available: Boolean)
data class SourceState(val stage: Stage = Stage.IDLE, val detail: String = "", val session: String = "", val endReason: String = "")
data class DiagnosticEvent(val atUs: Long, val kind: String, val detail: String)
interface SourceController {
    val state: StateFlow<SourceState>
    val peers: StateFlow<List<SourcePeer>>
    suspend fun discover()
    suspend fun connect(peer: SourcePeer, config: SourceConfig)
    suspend fun connectDirect(target: DirectTarget, config: SourceConfig)
    suspend fun stop()
    suspend fun setPaused(paused: Boolean)
    suspend fun releaseExistingGroup()
}

typealias Track = com.echo.xcast.media.ts.Track
/** Owned immutable-by-contract bytes; consumers never retain MediaCodec buffers. ptsUs is monotonic. */
typealias EncodedAccessUnit = com.echo.xcast.media.ts.EncodedAccessUnit
data class PreparedMediaInfo(val video: com.echo.xcast.media.ts.AvcVideoInfo, val audio: AudioMode,
    val sampleRate: Int = 48000, val channels: Int = 2) {
    fun validate(config: SourceConfig) {
        require(video.width == config.video.width && video.height == config.video.height && video.profile == config.avcProfile &&
            video.level <= config.avcLevel) { "Prepared AVC format does not match the selected WFD mode: $this" }
        require(video.frameRate?.let { kotlin.math.abs(it - config.video.fps) < 0.2 } != false) { "SPS frame rate disagrees with WFD mode" }
        val macroblocks = ((video.width + 15) / 16) * ((video.height + 15) / 16)
        val maxBlocksPerSecond = when (video.level) { 30 -> 40500; 31 -> 108000; 32 -> 216000; 40, 41 -> 245760; 42 -> 522240; else -> 0 }
        require(macroblocks.toLong() * config.video.fps <= maxBlocksPerSecond) { "Actual SPS level cannot carry the selected resolution/frame rate" }
        require(audio == config.audio && (audio == AudioMode.NONE || sampleRate == 48000 && channels == 2)) { "Prepared audio differs from negotiation" }
    }
}
interface MediaProducer : AutoCloseable {
    val preparedMedia: PreparedMediaInfo
    suspend fun prepare()
    suspend fun run(output: (EncodedAccessUnit) -> Unit)
    fun requestIdr()
    fun pause(value: Boolean)
}

/** All fault defaults are off. Positions are relative to PLAY, except listenDelayMs. */
data class FaultPlan(
    val seed: Long = 1,
    val dropEvery: Int = 0,
    val dropPercent: Int = 0,
    val duplicateEvery: Int = 0,
    val reorderEvery: Int = 0,
    val delayMs: Int = 0,
    val bandwidthKbps: Int = 0,
    val burstAtMs: Long = 5000,
    val burstDurationMs: Int = 0,
    val listenDelayMs: Int = 0,
    val capabilityDelayMs: Int = 0,
    val firstMediaDelayMs: Int = 0,
    val idrDelayMs: Int = 0,
    val ignoreIdr: Boolean = false,
    val rtspFragmentBytes: Int = 0,
    val rtspCoalesceMs: Int = 0,
    val restartAtMs: Long = 0,
    val sequenceRestartAtMs: Long = 0,
    val disconnectAtMs: Long = 0,
    val groupDisconnectAtMs: Long = 0,
    val timestampJumpAtMs: Long = 0,
    val omitParameterSets: Boolean = false,
    val audioGapAtMs: Long = 0,
    val audioGapDurationMs: Int = 0,
) {
    init {
        require(dropEvery in 0..1_000_000 && duplicateEvery in 0..1_000_000 && reorderEvery in 0..1_000_000)
        require(dropPercent in 0..100 && delayMs in 0..10_000 && bandwidthKbps in 0..100_000)
        require(burstDurationMs in 0..60_000 && burstAtMs >= 0)
        require(listenDelayMs in 0..120_000 && capabilityDelayMs in 0..60_000)
        require(firstMediaDelayMs in 0..60_000 && idrDelayMs in 0..60_000)
        require(rtspFragmentBytes in 0..65536 && restartAtMs >= 0 && disconnectAtMs >= 0)
        require(rtspCoalesceMs in 0..1000 && sequenceRestartAtMs >= 0 && groupDisconnectAtMs >= 0)
        require(rtspCoalesceMs == 0 || rtspFragmentBytes == 0) { "Choose either RTSP fragmentation or coalescing" }
        require(timestampJumpAtMs >= 0 && audioGapAtMs >= 0 && audioGapDurationMs in 0..60_000)
    }
}
