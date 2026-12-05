package com.echo.xcast.api

/** Optional per-source retention of a stopped video. Called on the coordinator actor.
 * Atomically check protocol activity and invoke retire if idle, or return the remaining delay. */
interface StoppedVideoRetention {
    val idleTimeoutMs: Long
    /** Optional grace after natural video completion. Read-only polling does not extend it. */
    val endedTimeoutMs: Long? get() = null
    fun checkStoppedVideo(session: CastSession, revision: Long, retire: () -> Unit): Long
}

fun interface CommandSink {
    suspend fun submit(command: CastCommand): CommandResult
    suspend fun submit(command: CastCommand, context: RequestContext): CommandResult = submit(command)
    /** A new source was refused before submitting media. Discovery probes must not call this. */
    fun reportCapacityExceeded() = Unit
}

/**
 * start/stop 由核心的独立生命周期任务串行调用；阻塞网络操作必须切换到 IO。
 * 启停不会阻塞核心消费者，真实协议栈在自己的线程处理网络，然后调用 sink。
 * publish 只更新协议侧快照/触发异步通知，不向核心再次提交同一个控制命令。
 */
interface ProtocolAdapter {
    val id: ProtocolId
    val visibleToUser: Boolean get() = true
    val controls: ProtocolControlPort? get() = null
    /** Optional live discovery health; collected only within the current start generation. */
    val receiverState: kotlinx.coroutines.flow.StateFlow<ReceiverState>? get() = null
    suspend fun start(sink: CommandSink)
    fun publish(snapshot: CastSnapshot)
    suspend fun stop()
    /** Local teardown notification; never echoes a remote disconnect. Must be cancellable. */
    suspend fun disconnect(session: CastSession, reason: DisconnectReason) = Unit
    suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) {
        target.session?.let { disconnect(it, reason) }
    }
    /** Force-close only this target after the graceful disconnect deadline. */
    suspend fun abort(target: DisconnectTarget) = Unit
}

/**
 * 不暴露 Context、Surface 或具体播放器。Android 画面绑定由外层负责。
 * 控制方法同步应用播放意图（或抛错），实际加载、进度、结束通过事件反馈。
 * 方法不可阻塞；异步任务必须由 close 取消。事件发送不可在方法内阻塞等待。
 * 真实播放器接入时可扩充缓冲/实际播放事件，不能把受理结果当成解码成功。
 */
interface MediaPresentationPort {
    fun load(media: MediaItem, version: Long)
    fun stop(version: Long)
    fun close()
}

interface TimelineControl {
    fun play()
    fun pause()
    fun seekTo(positionMs: Long)
    /** Only backends with completion feedback may accept resume-on-completion seeks. */
    val reportsSeekCompletion: Boolean get() = false
    fun seekTo(positionMs: Long, seekId: Long) = seekTo(positionMs)
}

interface AudioControl {
    fun setVolume(level: Int, muted: Boolean) = Unit
}

/** Video implementation today; images only need MediaPresentationPort. */
interface PlaybackPort : RenderSession, TimelineControl, AudioControl {
    override val capabilities: RenderCapabilities get() = RenderCapabilities.VIDEO
    override val timeline: TimelineControl get() = this
    override val audio: AudioControl get() = this
}

fun interface PlaybackFactory : RenderFactory {
    fun create(events: PlaybackEventSink): PlaybackPort
    fun create(sessionId: SessionId, events: PlaybackEventSink): PlaybackPort = create(events)
    override fun capabilities(media: MediaItem): RenderCapabilities? =
        RenderCapabilities.VIDEO.takeIf { media.input is MediaInput.Url && media.kind in listOf(MediaKind.UNKNOWN, MediaKind.VIDEO) }
    override suspend fun create(sessionId: SessionId, media: MediaItem, events: PlaybackEventSink): RenderSession = create(sessionId, events)
}

fun interface PlaybackEventSink {
    suspend fun send(event: PlaybackEvent)
}

sealed interface PlaybackEvent {
    val version: Long
    data class MirrorPlaybackChanged(override val version: Long, val state: MirrorPlaybackState) : PlaybackEvent
    data class KindResolved(override val version: Long, val kind: MediaKind) : PlaybackEvent
    data class Presented(override val version: Long) : PlaybackEvent
    data class FirstOutput(override val version: Long, val kind: OutputKind, val occurredAtMs: Long,
        val observedAtMs: Long, val observation: OutputObservation) : PlaybackEvent
    data class StartupProgress(override val version: Long, val milestone: StartupMilestone,
        val occurredAtMs: Long) : PlaybackEvent
    /** Output policy (focus/volume), never evidence that media data has arrived. */
    data class AudioOutputAllowed(override val version: Long, val allowed: Boolean) : PlaybackEvent
    /** Nonfatal track failure; null clears the warning after successful audio output. */
    data class AudioIssue(override val version: Long, val detail: String?) : PlaybackEvent
    data class CapabilitiesChanged(override val version: Long, val capabilities: RenderCapabilities) : PlaybackEvent
    data class MetadataChanged(override val version: Long, val metadata: MediaMetadata) : PlaybackEvent
    data class Ready(override val version: Long, val durationMs: Long?, val seekable: Boolean = true) : PlaybackEvent
    data class SeekCompleted(override val version: Long, val seekId: Long) : PlaybackEvent
    /** 实际播放器事件：控制方法的返回值不代表开始出声/出画面。 */
    data class Status(override val version: Long, val playback: PlaybackState, val positionMs: Long,
        val durationMs: Long?, val seekable: Boolean, val timeline: TimelineObservation? = null) : PlaybackEvent
    data class Progress(override val version: Long, val positionMs: Long) : PlaybackEvent
    data class Ended(override val version: Long) : PlaybackEvent
    data class Failed(override val version: Long, val detail: String,
        val code: CastError = CastError.PLAYBACK_FAILED) : PlaybackEvent
}
