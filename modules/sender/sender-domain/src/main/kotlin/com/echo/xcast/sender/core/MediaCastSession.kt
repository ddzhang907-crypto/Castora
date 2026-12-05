package com.echo.xcast.sender.core

import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/** Serial media ownership. Browsing never mutates this session; every control captures a generation. */
class MediaCastSession(private val control: RendererControl, private val publisher: MediaPublisher,
    private val scope: CoroutineScope) : SenderController {
    private val mutable = MutableStateFlow(SenderSnapshot())
    override val state = mutable.asStateFlow()
    private val mutex = Mutex()
    private val sequence = AtomicLong()
    private var lease: MediaLease? = null
    private var polling: Job? = null
    private var slide: Job? = null
    override suspend fun start(device: SenderDevice, queue: List<MediaEntry>, index: Int, resume: Boolean) {
        replace(device, queue, index, resume, null)
    }
    private suspend fun replace(device: SenderDevice, queue: List<MediaEntry>, index: Int,
        resume: Boolean, expected: Long?) {
        require(queue.size in 1..256 && index in queue.indices)
        require(queue.all { it.kind == queue[index].kind })
        val generation = if (expected == null) sequence.incrementAndGet() else {
            if (!sequence.compareAndSet(expected, expected + 1)) return
            expected + 1
        }
        mutex.withLock {
            if (generation != sequence.get()) return
            val previous = mutable.value
            var candidate: MediaLease? = null
            try {
                // Validate and publish before touching the current remote playback.
                control.prepare(device)
                candidate = publisher.publish(queue[index], device)
                if (generation != sequence.get()) { candidate.close(); return }
                polling?.cancel(); slide?.cancel()
                previous.device?.takeIf { previous.active && it.id != device.id }?.let {
                    runCatching { withTimeout(2_000) { control.stop(it) } }
                }
                val oldLease = lease
                lease = candidate
                mutable.value = SenderSnapshot(generation, CastPhase.PREPARING, device, queue.toList(), index,
                    intervalSeconds = previous.intervalSeconds, loop = previous.loop,
                    slideshow = previous.slideshow && queue[index].kind == MediaKind.PHOTO)
                try {
                    control.setMedia(device, candidate)
                    control.play(device)
                } finally { oldLease?.close() }
                var remote = withTimeoutOrNull(15_000) {
                    var result = control.query(device)
                    while (result.phase !in setOf(CastPhase.PLAYING, CastPhase.PAUSED)) {
                        delay(250); result = control.query(device)
                    }
                    result
                } ?: error("接收端未开始播放，请检查文件格式后重试")
                var notice = ""
                if (resume && previous.item?.uri == queue[index].uri) {
                    if (previous.remote?.positionMs?.let { it > 0 } == true) {
                        if (remote.canSeek) control.seek(device, previous.remote!!.positionMs)
                        else notice = "新设备不支持进度跳转，已从头播放"
                    }
                    if (previous.phase == CastPhase.PAUSED) {
                        if (remote.canPause) control.pause(device) else notice = "新设备不支持暂停，已开始播放"
                    }
                    remote = control.query(device)
                }
                if (generation == sequence.get()) {
                    mutable.value = mutable.value.copy(phase = remote.phase, remote = remote, message = notice)
                    observe(generation, device)
                    armSlide()
                }
            } catch (cancelled: CancellationException) {
                candidate?.close()
                if (generation == sequence.get()) {
                    if (mutable.value.generation == generation) {
                        lease = null
                        mutable.value = mutable.value.copy(phase = CastPhase.FAILED, message = "投屏准备已取消", slideshow = false)
                    } else {
                        sequence.compareAndSet(generation, previous.generation)
                        if (previous.active && previous.device != null) { observe(previous.generation, previous.device!!); armSlide() }
                    }
                }
                throw cancelled
            } catch (failure: Exception) {
                candidate?.close()
                if (generation == sequence.get()) {
                    if (mutable.value.generation == generation) {
                        lease = null
                        mutable.value = mutable.value.copy(phase = CastPhase.FAILED, message = failure.message.orEmpty())
                    } else {
                        sequence.compareAndSet(generation, previous.generation)
                        mutable.value = previous.copy(message = failure.message.orEmpty())
                        if (previous.active && previous.device != null) { observe(previous.generation, previous.device!!); armSlide() }
                    }
                }
            }
        }
    }
    private fun observe(generation: Long, device: SenderDevice) {
        polling?.cancel()
        polling = scope.launch {
            var failures = 0
            while (isActive && mutable.value.generation == generation) {
                delay(1_000)
                mutex.withLock {
                    if (mutable.value.generation != generation || generation != sequence.get()) return@launch
                    try {
                        val remote = control.query(device)
                        if (remote.uri.isNotBlank() && remote.uri != lease?.url) {
                            lease?.close(); lease = null; slide?.cancel()
                            mutable.value = mutable.value.copy(phase = CastPhase.FAILED, message = "接收端内容已被更换，本次投屏已结束", slideshow = false)
                            return@launch // Never stop another controller's media.
                        }
                        failures = 0
                        mutable.value = mutable.value.copy(phase = remote.phase, remote = remote,
                            message = mutable.value.message.takeUnless { it == "暂时无法获取播放状态" }.orEmpty())
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) {
                        failures++
                        mutable.value = mutable.value.copy(message = "暂时无法获取播放状态")
                        if (failures >= 5) {
                            lease?.close(); lease = null; slide?.cancel()
                            mutable.value = mutable.value.copy(phase = CastPhase.FAILED, slideshow = false, message = "连接已中断，请检查网络后重试")
                            return@launch
                        }
                    }
                }
            }
        }
    }
    private suspend fun command(expected: Long, operation: suspend (SenderSnapshot, SenderDevice) -> Unit) {
        mutex.withLock {
            val s = mutable.value
            if (s.generation != expected || !s.active || sequence.get() != expected) return
            try { operation(s, s.device ?: return) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { mutable.value = mutable.value.copy(message = failure.message.orEmpty()) }
        }
    }
    override suspend fun stop(expected: Long) {
        if (mutable.value.generation != expected) return
        if (!sequence.compareAndSet(expected, expected + 1)) return
        val generation = expected + 1
        polling?.cancel(); slide?.cancel()
        mutex.withLock {
            if (generation != sequence.get()) return
            val old = mutable.value
            mutable.value = old.copy(generation = generation, phase = CastPhase.STOPPING)
            val confirmed = old.device?.takeIf { old.active }?.let {
                runCatching { withTimeout(2_000) { control.stop(it) } }.isSuccess
            } ?: true
            lease?.close(); lease = null
            mutable.value = SenderSnapshot(generation, message = if (confirmed) "" else "已停止本机供给，接收端未确认停止")
        }
    }
    override suspend fun playPause(expected: Long) = command(expected) { s, d ->
        if (s.item?.kind == MediaKind.PHOTO) return@command
        if (s.phase == CastPhase.PLAYING && s.remote?.canPause == true) control.pause(d)
        else if (s.phase in setOf(CastPhase.PAUSED, CastPhase.ENDED)) control.play(d)
        val remote = control.query(d); mutable.value = s.copy(phase = remote.phase, remote = remote)
    }
    override suspend fun seek(expected: Long, positionMs: Long) = command(expected) { s, d ->
        if (s.remote?.canSeek == true && s.item?.kind != MediaKind.PHOTO) control.seek(d, positionMs.coerceIn(0, s.remote!!.durationMs))
    }
    override suspend fun volume(expected: Long, value: Int) = command(expected) { s, d ->
        if (s.remote?.canVolume == true && s.item?.kind != MediaKind.PHOTO) control.volume(d, value.coerceIn(0, 100))
    }
    override suspend fun mute(expected: Long, value: Boolean) = command(expected) { s, d ->
        if (s.remote?.canMute == true && s.item?.kind != MediaKind.PHOTO) control.mute(d, value)
    }
    override suspend fun next(expected: Long, direction: Int) {
        val s = mutable.value
        if (s.generation != expected || !s.active) return
        val index = s.index + direction
        if (index in s.queue.indices) replace(s.device ?: return, s.queue, index, false, expected)
        else if (s.slideshow && s.loop) replace(s.device ?: return, s.queue, 0, false, expected)
        else slideshow(expected, false, s.intervalSeconds, s.loop)
    }
    override suspend fun slideshow(expected: Long, enabled: Boolean, seconds: Int, loop: Boolean) {
        require(seconds in setOf(3, 5, 10))
        command(expected) { s, _ ->
            mutable.value = s.copy(slideshow = enabled && s.item?.kind == MediaKind.PHOTO, intervalSeconds = seconds, loop = loop)
            armSlide()
        }
    }
    private fun armSlide() {
        slide?.cancel()
        val s = mutable.value
        if (!s.slideshow || s.phase != CastPhase.PLAYING) return
        slide = scope.launch { delay(s.intervalSeconds * 1_000L); slide = null; next(s.generation, 1) }
    }
}
