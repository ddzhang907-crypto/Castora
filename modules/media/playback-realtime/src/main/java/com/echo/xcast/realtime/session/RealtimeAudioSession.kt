package com.echo.xcast.realtime.session

import com.echo.xcast.realtime.OpusDecoder
import com.echo.xcast.realtime.RealtimeOptions
import com.echo.xcast.realtime.audio.AudioTrackSink
import com.echo.xcast.realtime.audio.OboeAudioSink
import com.echo.xcast.realtime.audio.RealtimeAudioPolicy
import com.echo.xcast.realtime.audio.RealtimeAudioSink
import com.echo.xcast.realtime.diagnostics.LatencyWindow
import com.echo.xcast.realtime.sync.BoundedAvClock
import com.echo.xcast.realtime.sync.MirrorAvSync

import android.media.*
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.AudioDecoderPreference
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow

/** One AU + one codec-owned PCM output. All AudioTrack/codec calls stay on the audio worker.
 * Focus is marshalled to Main, shared with every other backend. Audio never waits for video.
 */
internal class RealtimeAudioSession(
    private val id: SessionId,
    private val samples: SampleStreamResolver,
    private val events: PlaybackEventSink,
    audioFocus: AudioFocusPort?,
    private val log: LogSink,
    private val music: Boolean = false,
    private val options: RealtimeOptions = RealtimeOptions(),
    private val avClock: BoundedAvClock? = null,
    private val mirrorSync: MirrorAvSync? = null,
    private val diagnostics: DiagnosticsSink = DiagnosticsSink.NONE,
) : AudioControl {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var allowed = false
    @Volatile private var level = 100
    @Volatile private var muted = true
    @Volatile private var gateGeneration = 0L
    @Volatile private var closed = false
    private var demand = false // Main only
    private var requested = false // Audio worker only; avoid a Main task per poll/sample.
    private val focus = audioFocus?.register { value ->
        if (allowed != value) { allowed = value; gateGeneration++; avClock?.clear(); mirrorSync?.clear() }
    }
    private var job: Job? = null
    private var retirement: CompletableDeferred<Unit>? = null

    override fun setVolume(level: Int, muted: Boolean) {
        val next = level.coerceIn(0, 100)
        val changed = (this.muted || this.level == 0) != (muted || next == 0)
        this.level = next; this.muted = muted
        if (changed) { gateGeneration++; avClock?.clear(); mirrorSync?.clear() }
        focus?.update(demand && !muted && next > 0, retry = !muted && next > 0)
    }
    private fun demand(value: Boolean) {
        if (requested == value) return
        requested = value
        main.launch {
            if (closed || demand == value) return@launch
            demand = value
            focus?.update(value && !muted && level > 0)
        }
    }
    fun closeWhenReleased(released: () -> Unit) {
        close()
        val worker = retirement
        if (worker == null) released() else worker.invokeOnCompletion { released() }
    }
    fun close() {
        if (closed) return
        closed = true; avClock?.clear(); mirrorSync?.clear(); focus?.close(); main.cancel(); job?.cancel()
    }

    fun load(input: MediaInput.SampleStream, version: Long) {
        check(job == null && !closed)
        val descriptions = MutableStateFlow(input.tracks)
        main.launch {
            try { samples.tracks(input.resource).collect { descriptions.value = it } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                log.write(TAG, "session=${id.value} track descriptions unavailable", failure)
                if (!closed) events.send(PlaybackEvent.AudioIssue(version, "Audio track unavailable"))
            }
        }
        val ready = CompletableDeferred<Handler>()
        val retired = CompletableDeferred<Unit>().also { retirement = it }
        val thread = object : HandlerThread("XCastAudio-${id.value.take(8)}",
            if (input.audioBuffering != AudioBuffering.CONTINUITY) android.os.Process.THREAD_PRIORITY_AUDIO
            else android.os.Process.THREAD_PRIORITY_DEFAULT) {
            override fun onLooperPrepared() {
                ready.complete(Handler(looper))
                if (closed) quitSafely()
            }
            override fun run() {
                try { super.run() }
                finally {
                    ready.completeExceptionally(IllegalStateException("Audio worker stopped"))
                    retired.complete(Unit)
                }
            }
        }.apply { start() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        job = scope.launch {
            withContext(ready.await().asCoroutineDispatcher()) { AudioWorker(input, version, descriptions).run() }
        }
        job?.invokeOnCompletion {
            scope.cancel()
            ready.invokeOnCompletion { thread.quitSafely() }
        }
    }
    // Keep worker state in fields instead of spilling every local at each suspension point.
    // This keeps the coroutine DEX method small on the TV runtime.
    private inner class AudioWorker(
        private val input: MediaInput.SampleStream,
        private val version: Long,
        private val descriptions: MutableStateFlow<List<MediaTrack>>,
    ) {
        private val ultra get() = input.audioBuffering == AudioBuffering.ULTRA_LOW_LATENCY && format?.mimeType == "audio/opus"
        private val tolerateBursts get() = input.audioBuffering == AudioBuffering.BURST_TOLERANT
        private val interactive = input.audioBuffering != AudioBuffering.CONTINUITY
        private val maxAgeUs get() = if (tolerateBursts) RealtimeAudioPolicy.MAX_AGE_US else if (ultra) 60_000L else if (interactive) 150_000L else RealtimeAudioPolicy.MAX_AGE_US
        private fun stale(receivedUs: Long, nowUs: Long) = RealtimeAudioPolicy.stale(receivedUs, nowUs, maxAgeUs)
        private var lease: SampleStreamLease? = null
        private var codec: MediaCodec? = null
        private var opus: OpusDecoder? = null
        private var output: RealtimeAudioSink? = null
        private var outputReady = false
        private var oboeFailed = false
        private var pcmReceived = 0L
        private var pcmSourceUs: Long? = null
        private var pcmWrittenFrames = 0L
        private val sourceTimes = linkedMapOf<Long, Long?>()
        private var writeZero = 0L
        private var outputDrops = 0L
        private var decoderTimeouts = 0L
        private var streamEpoch = 0L
        private val boundaryCauses = linkedMapOf<String, Long>()
        private var boundaryReportAt = 0L
        private val inputLatency = LatencyWindow()
        private val decodeLatency = LatencyWindow()
        private var format: MediaTrack? = null
        private var failedGeneration = -1L
        private var pending: SampleInfo? = null
        private var pcmIndex = -1
        private var pcm: ByteBuffer? = null
        private val rawPcm by lazy { ByteBuffer.allocateDirect(RealtimeAudioPolicy.MAX_AU_BYTES) }
        private var pcmAt = 0L
        private var submitted = 0L
        private var writtenFrames = 0L
        private var maxPlayedHead = 0L
        private var flushes = 0L
        private var discontinuities = 0L
        private var dropped = 0L
        private var reportAt = 0L
        private var reportCount = 0
        private var debugLogAt = 0L
        private var maxInputAge = 0L
        private var gate = gateGeneration
        private var warned = false
        private var received = false
        private var presented = false
        private var startupReady = false
        private var reportedGate: Boolean? = null
        private var decoderBudgetUs = 40_000L
        private val submittedAt = java.util.ArrayDeque<Long>()
        private val info = MediaCodec.BufferInfo()
        private val pool = SampleBufferPool(RealtimeAudioPolicy.MAX_AU_BYTES, 1)
        private fun releaseOutput() {
            avClock?.clear(); mirrorSync?.clear(); sourceTimes.clear(); pcmSourceUs = null
            pcm = null; pcmIndex = -1
            output?.let { runCatching { it.close() } }; output = null
            outputReady = false
            writtenFrames = 0
        }
        private fun audioBoundary(action: String, reason: String) {
            if (!options.audioCatchUp && !interactive) return
            val count = (boundaryCauses[reason] ?: 0) + 1
            boundaryCauses[reason] = count
            val now = System.nanoTime() / 1000
            if (count > 1 && reason != "STREAM_EPOCH" && reason != "FORMAT_CHANGE" && now < boundaryReportAt) return
            boundaryReportAt = now + 30_000_000
            val sink = runCatching { output?.diagnostics() }.getOrNull()
            log.write(TAG, "session=${id.value} audio boundary action=$action reason=$reason epoch=$streamEpoch " +
                "codecPending=${submittedAt.size} pendingPcmFrames=${(pcm?.remaining() ?: 0) / 4} " +
                "decodeAgeUs=${if (pcm != null) now - pcmAt else -1} sourceAgeUs=${if (pcm != null && pcmReceived > 0) now - pcmReceived else -1} " +
                "allowed=$allowed muted=$muted level=$level counts=$boundaryCauses before=[$sink]", null)
        }
        private fun reset(reason: String) {
            audioBoundary("release", reason)
            releaseOutput(); pending = null; submittedAt.clear()
            codec?.let { runCatching { it.release() } }; codec = null
            opus?.close(); opus = null
            demand(false)
        }
        private fun flushPlayback(reason: String) {
            avClock?.clear(); mirrorSync?.clear(); sourceTimes.clear(); pcmSourceUs = null
            // A skipped AAC AU is not a new codec configuration. Recreating
            // a cold decoder here can exceed the native 40ms queue again,
            // causing another discontinuity and an endless startup loop.
            audioBoundary("flush", reason)
            codec?.flush(); pending = null; pcm = null; pcmIndex = -1; submittedAt.clear()
            opus?.reset()
            output?.let {
                maxPlayedHead = maxOf(maxPlayedHead, it.head)
                flushes++; it.flush(); writtenFrames = 0
            }
        }
        private fun create(track: MediaTrack) {
            if (track.mimeType == "audio/opus") {
                opus = OpusDecoder(track); outputReady = true
                check(focus != null) { "Audio focus unavailable" }; demand(true)
                log.write(TAG, "session=${id.value} codec=libopus rate=48000 generation=${track.formatGeneration}", null)
                return
            }
            if (track.mimeType == "audio/raw") {
                require(RealtimeAudioPolicy.supported(track))
                outputReady = true
                check(focus != null) { "Audio focus unavailable" }
                demand(true)
                log.write(TAG, "session=${id.value} codec=LPCM rate=${track.sampleRate} generation=${track.formatGeneration}", null)
                return
            }
            val profile = RealtimeAudioPolicy.profile(track)
            // AAC-LC needs codec priming across several 1024-sample AUs.
            // Keep at most four in flight; a 40ms decoder deadline would
            // repeatedly flush it before its first output on this TV.
            decoderBudgetUs = if (profile == 2) 100_000 else 40_000
            val config = MediaFormat.createAudioFormat(track.mimeType, track.sampleRate, track.channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
                setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, RealtimeAudioPolicy.MAX_AU_BYTES)
                if (interactive) setInteger(MediaFormat.KEY_PRIORITY, 0)
                setByteBuffer("csd-0", ByteBuffer.wrap(track.codecSpecificData.single().copyBytes()))
            }
            val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter {
                !it.isEncoder && track.mimeType in it.supportedTypes &&
                    runCatching { it.getCapabilitiesForType(track.mimeType).isFormatSupported(config) }.getOrDefault(false)
            }
            val name = AudioDecoderPreference.order(track.mimeType, candidates) { it.name }.firstOrNull()?.name
                ?: error("No platform AAC decoder for profile=$profile")
            val next = MediaCodec.createByCodecName(name)
            try { next.configure(config, null, null, 0); next.start(); codec = next }
            catch (failure: Exception) { next.release(); throw failure }
            log.write(TAG, "session=${id.value} codec=$name profile=$profile generation=${track.formatGeneration}", null)
        }
        private fun validateOutput(config: MediaFormat) {
            check(config.getInteger(MediaFormat.KEY_SAMPLE_RATE) == requireNotNull(format).sampleRate && config.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2)
            check(!config.containsKey(MediaFormat.KEY_PCM_ENCODING) || config.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
            outputReady = true
        }
        private fun createAudioOutput(): RealtimeAudioSink {
            if (options.audio == RealtimeOptions.AudioOutput.OBOE && !oboeFailed) {
                try {
                    val sink = OboeAudioSink(requireNotNull(format).sampleRate, options.audioCatchUp, interactive, ultra, tolerateBursts)
                    try { log.write(TAG, "session=${id.value} ${sink.diagnostics()}", null); return sink }
                    catch (failure: Exception) { sink.close(); throw failure }
                } catch (failure: Exception) { oboeFailed = true; log.write(TAG, "session=${id.value} Oboe open failed; fallback=AudioTrack", failure) }
                catch (failure: LinkageError) { oboeFailed = true; log.write(TAG, "session=${id.value} Oboe unavailable; fallback=AudioTrack", failure) }
            }
            return AudioTrackSink(requireNotNull(format).sampleRate).also { log.write(TAG, "session=${id.value} AudioTrack ${it.diagnostics()}", null) }
        }
        private fun fallback(failure: Exception) {
            avClock?.clear(); mirrorSync?.clear()
            log.write(TAG, "session=${id.value} Oboe disconnected; fallback=AudioTrack", failure)
            output?.close(); output = null; oboeFailed = true; writtenFrames = 0
            if (allowed && !muted && level > 0) output = createAudioOutput()
        }
        private suspend fun fail(failure: Exception) {
            failedGeneration = format?.formatGeneration ?: -1
            reset("AUDIO_FAILURE"); warned = true
            log.write(TAG, "session=${id.value} audio unavailable generation=$failedGeneration", failure)
            events.send(PlaybackEvent.AudioIssue(version, failure.message ?: "Audio unavailable"))
        }

        suspend fun run() {
            try {
                requireNotNull(pool.acquire()).use { borrowed ->
                    val buffer = borrowed.buffer
                    while (currentCoroutineContext().isActive && !closed) {
                        val outputAllowed = allowed && !muted && level > 0
                        if (music && reportedGate != outputAllowed) {
                            reportedGate = outputAllowed
                            events.send(PlaybackEvent.AudioOutputAllowed(version, outputAllowed))
                        }
                        var progress = false
                        try {
                            if (lease == null) {
                                val track = descriptions.value.firstOrNull { it.mimeType.startsWith("audio/") }
                                if (track == null) { delay(10); continue }
                                if (failedGeneration == track.formatGeneration) { delay(10); continue }
                                format = track
                                lease = samples.open(input.resource, track.id)
                            }
                            lease?.setOutputDelayBudgetUs(mirrorSync?.outputDelayBudgetUs() ?: 0)
                            if (gate != gateGeneration) {
                                gate = gateGeneration
                                flushPlayback("OUTPUT_GATE")
                                if (output?.immediateCopy == true && (!allowed || muted || level == 0)) {
                                    output?.close(); output = null; writtenFrames = 0
                                }
                            }
                            if (!presented && allowed && !muted && level > 0 && (output?.head ?: 0) > 0) {
                                presented = true
                                val at = System.nanoTime() / 1_000_000
                                events.send(PlaybackEvent.FirstOutput(version, OutputKind.AUDIO, at, at, OutputObservation.AUDIO_SINK))
                                if (music) {
                                    events.send(PlaybackEvent.Presented(version))
                                    events.send(PlaybackEvent.Status(version, PlaybackState.PLAYING, 0, null, false))
                                }
                            }
                            if (pending == null) {
                                when (val result = requireNotNull(lease).read(buffer, 0)) {
                                    is SampleReadResult.FormatChanged -> {
                                        // An epoch change invalidates queued samples, not the AAC configuration.
                                        // Retain the primed decoder when only transport continuity changed.
                                        streamEpoch = result.streamEpoch
                                        if (format == result.track) flushPlayback("STREAM_EPOCH") else reset("FORMAT_CHANGE")
                                        format = result.track; received = false; progress = true
                                        if (failedGeneration != result.track.formatGeneration) failedGeneration = -1
                                    }
                                    is SampleReadResult.Sample -> {
                                        progress = true; received = true
                                        val sample = result.info
                                        val now = System.nanoTime() / 1000
                                        if (sample.receivedTimeUs > 0) {
                                            maxInputAge = maxOf(maxInputAge, now - sample.receivedTimeUs)
                                            inputLatency.add(now - sample.receivedTimeUs)
                                        }
                                        // A transport gap does not invalidate the AAC configuration or
                                        // PCM already decoded before it. Keep both; the sink conceals
                                        // starvation and rebuilds bounded headroom. Epoch/focus changes
                                        // above still flush, as do actual decoder timeouts below.
                                        if (sample.discontinuity) discontinuities++
                                        if (stale(sample.receivedTimeUs, now) || format?.formatGeneration == failedGeneration) dropped++
                                        else {
                                            if (codec == null && opus == null && !outputReady) create(requireNotNull(format))
                                            pending = sample
                                        }
                                    }
                                    SampleReadResult.EndOfStream -> { reset("END_OF_STREAM"); received = false; delay(10) }
                                    SampleReadResult.Closed -> {
                                        // A negotiated track removal/replacement retires only this lease.
                                        // Keep the worker subscribed so audio can be added again later.
                                        failedGeneration = format?.formatGeneration ?: -1
                                        reset("TRACK_RETIRED"); lease?.close(); lease = null; received = false
                                        delay(2)
                                        continue
                                    }
                                    is SampleReadResult.BufferTooSmall -> error("Audio AU exceeds bound: ${result.requiredSize}")
                                    is SampleReadResult.Error -> error("Audio read failed: ${result.code}")
                                    SampleReadResult.Timeout -> Unit
                                }
                            }
                            val active = codec
                            if (active != null) {
                                if (RealtimeAudioPolicy.decoderStalled(submittedAt.size, submittedAt.peekLast(),
                                        System.nanoTime() / 1000, decoderBudgetUs)) {
                                    audioBoundary("flush", "DECODER_TIMEOUT")
                                    active.flush(); submittedAt.clear(); pcmIndex = -1; pcm = null; dropped++; decoderTimeouts++
                                    avClock?.clear(); mirrorSync?.clear(); sourceTimes.clear(); pcmSourceUs = null
                                    output?.let {
                                        maxPlayedHead = maxOf(maxPlayedHead, it.head)
                                        flushes++; it.flush(); writtenFrames = 0
                                    }
                                }
                                if (pcmIndex < 0) {
                                    val index = active.dequeueOutputBuffer(info, 0)
                                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                        // Some vendors repeat this event after flush with identical PCM.
                                        // validateOutput rejects actual rate/layout changes; keep a live sink.
                                        validateOutput(active.outputFormat)
                                        if (output == null && options.audio == RealtimeOptions.AudioOutput.AUDIO_TRACK) output = createAudioOutput()
                                        progress = true
                                        check(focus != null) { "Audio focus unavailable" }
                                        demand(true)
                                    } else if (index >= 0) {
                                        submittedAt.pollFirst()?.let { decodeLatency.add(System.nanoTime() / 1000 - it) }
                                        pcmReceived = info.presentationTimeUs
                                        pcmSourceUs = sourceTimes.remove(info.presentationTimeUs)
                                        pcmWrittenFrames = 0
                                        pcmIndex = index; pcmAt = System.nanoTime() / 1000
                                        pcm = requireNotNull(active.getOutputBuffer(index)).apply { position(info.offset); limit(info.offset + info.size) }
                                        progress = true
                                    }
                                }
                            }
                            if (opus != null && pcm == null) pending?.let { sample ->
                                val at = System.nanoTime() / 1000
                                if (stale(sample.receivedTimeUs, at)) dropped++ else {
                                    pcm = requireNotNull(opus).decode(buffer, sample.size, requireNotNull(sample.durationUs), sample.sequence)
                                    decodeLatency.add(System.nanoTime() / 1000 - at)
                                    pcmReceived = sample.receivedTimeUs; pcmSourceUs = sample.presentationTimeUs.takeIf { sample.presentationTimeValid }
                                    pcmWrittenFrames = 0; pcmAt = System.nanoTime() / 1000
                                    if (pcm == null) dropped++ else submitted++
                                }
                                pending = null; progress = true
                            }
                            if (format?.mimeType == "audio/raw" && pcm == null) pending?.let { sample ->
                                require(sample.size % 4 == 0) { "Incomplete stereo PCM frame" }
                                pcm = rawPcm.apply { clear(); put(buffer.duplicate()); flip() }
                                pcmAt = System.nanoTime() / 1000
                                pcmReceived = sample.receivedTimeUs
                                pcmSourceUs = sample.presentationTimeUs.takeIf { sample.presentationTimeValid }
                                pcmWrittenFrames = 0
                                pending = null; submitted++; progress = true
                            }
                            pcm?.let { bytes ->
                                if (!startupReady && bytes.hasRemaining()) {
                                    startupReady = true
                                    if (music) events.send(PlaybackEvent.StartupProgress(version, StartupMilestone.DECODER_READY, System.nanoTime() / 1_000_000))
                                }
                                val audible = allowed && !muted && level > 0
                                if (output == null && audible && outputReady) output = createAudioOutput()
                                val track = output
                                track?.volume(if (audible) level / 100f else 0f)
                                val syncWaitUs = mirrorSync?.audioDelayUs(System.nanoTime() / 1000) ?: 0
                                val age = System.nanoTime() / 1000 - pcmAt
                                val queuedUs = track?.clock()?.queuedDurationUs ?: 0
                                val nextPts = pcmSourceUs?.plus(pcmWrittenFrames * 1_000_000 / requireNotNull(format).sampleRate)
                                if (audible && (mirrorSync?.audioWaitUs(nextPts, queuedUs, System.nanoTime() / 1000) ?: 0) > 0) return@let
                                val played = track?.head ?: 0
                                maxPlayedHead = maxOf(maxPlayedHead, played)
                                val backlog = writtenFrames - played
                                if (!audible || track == null || age > maxAgeUs + syncWaitUs ||
                                    stale(pcmReceived, System.nanoTime() / 1000 - syncWaitUs) ||
                                    (!track.immediateCopy && backlog > requireNotNull(format).sampleRate * maxAgeUs / 1_000_000)) {
                                    if (audible && track != null) {
                                        audioBoundary("flush_pcm", when {
                                            age > maxAgeUs -> "PCM_DECODE_AGE"
                                            stale(pcmReceived, System.nanoTime() / 1000) -> "PCM_SOURCE_AGE"
                                            else -> "OUTPUT_BACKLOG"
                                        })
                                        flushes++; track.flush(); writtenFrames = 0
                                    }
                                    if (audible && track?.immediateCopy == true && (options.audioCatchUp || interactive)) outputDrops += bytes.remaining() / 4
                                    dropped++; bytes.position(bytes.limit())
                                    avClock?.clear(); mirrorSync?.clear()
                                } else if (bytes.hasRemaining()) {
                                    val requestedBytes = bytes.remaining()
                                    val heldUs = minOf(age, syncWaitUs)
                                    val count = try { track.write(bytes, pcmAt + heldUs, pcmReceived + heldUs) } catch (failure: Exception) {
                                        if (!track.immediateCopy) throw failure
                                        fallback(failure); bytes.position(bytes.limit()); 0
                                    }
                                    if (count == 0) writeZero++
                                    // Bounded retry keeps a partial write pending until the next callback
                                    // frees space; only an actual discard contributes to outputDrops.
                                    if (track.immediateCopy && !bytes.hasRemaining()) outputDrops += (requestedBytes - count) / 4
                                    writtenFrames += count / 4; progress = progress || count > 0
                                    pcmWrittenFrames += count / 4
                                    if (input.timebase == SampleTimebase.COMMON_SOURCE && count > 0) {
                                        val source = pcmSourceUs
                                        val clock = track.clock()
                                        val queuedUs = clock?.queuedDurationUs
                                        mirrorSync?.audio(source?.plus(pcmWrittenFrames * 1_000_000 / requireNotNull(format).sampleRate),
                                            queuedUs ?: 0, System.nanoTime() / 1000, clock?.timestampValid == true, syncWaitUs)
                                        if (source != null && queuedUs != null)
                                            avClock?.audioWritten(source + pcmWrittenFrames * 1_000_000 / requireNotNull(format).sampleRate,
                                                queuedUs, System.nanoTime() / 1000)
                                        else avClock?.clear()
                                    }
                                    if (count > 0 && warned) { warned = false; events.send(PlaybackEvent.AudioIssue(version, null)) }
                                }
                                if (!bytes.hasRemaining()) {
                                    if (pcmIndex >= 0) active?.releaseOutputBuffer(pcmIndex, false)
                                    pcmIndex = -1; pcm = null; progress = true
                                }
                            }
                            if (active != null) pending?.let { sample ->
                                if (stale(sample.receivedTimeUs, System.nanoTime() / 1000)) { pending = null; dropped++ }
                                else if (pcmIndex < 0 && submittedAt.size < 4) {
                                    val index = active.dequeueInputBuffer(0)
                                    if (index >= 0) {
                                        val destination = requireNotNull(active.getInputBuffer(index)).apply { clear() }
                                        check(destination.remaining() >= sample.size)
                                        destination.put(buffer)
                                        active.queueInputBuffer(index, 0, sample.size, sample.receivedTimeUs, 0)
                                        if (input.timebase == SampleTimebase.COMMON_SOURCE) {
                                            // Duplicate codec PTS is ambiguous; never associate it with a guessed source PTS.
                                            sourceTimes[sample.receivedTimeUs] = sample.presentationTimeUs.takeIf {
                                                sample.presentationTimeValid && !sourceTimes.containsKey(sample.receivedTimeUs) }
                                            while (sourceTimes.size > 8) sourceTimes.remove(sourceTimes.keys.first())
                                        }
                                        submittedAt.addLast(System.nanoTime() / 1000)
                                        submitted++; pending = null; progress = true
                                    }
                                }
                            }
                            val now = System.nanoTime() / 1000
                            if (now >= reportAt && received) {
                                val track = output
                                try { track?.checkHealth() } catch (failure: Exception) {
                                    if (track?.immediateCopy != true) throw failure
                                    fallback(failure)
                                }
                                maxPlayedHead = maxOf(maxPlayedHead, track?.head ?: 0)
                                // Preserve the original health/fallback cadence; only printing is slower.
                                reportCount++
                                reportAt = now + if (options.audioCatchUp && reportCount >= 2) 30_000_000 else 5_000_000
                            }
                            if (diagnostics.enabled && now >= debugLogAt && received) {
                                val track = output
                                val diagnostics = try { track?.diagnostics() } catch (failure: Exception) {
                                    if (track?.immediateCopy != true) throw failure
                                    fallback(failure); "backend=fallback"
                                }
                                log.write(TAG, "session=${id.value} submitted=$submitted dropped=$dropped maxInputAgeUs=$maxInputAge " +
                                    "writtenFrames=$writtenFrames head=${track?.head} " +
                                    "maxHead=$maxPlayedHead flushes=$flushes discontinuities=$discontinuities " +
                                    "writeZero=$writeZero outputDropFrames=$outputDrops decoderTimeouts=$decoderTimeouts " +
                                    "inputQueueUs[${inputLatency.summary()}] decodeUs[${decodeLatency.summary()}] " +
                                    "$diagnostics allowed=$allowed muted=$muted" +
                                    if (options.audioCatchUp) " boundaryCauses=$boundaryCauses" else "", null)
                                debugLogAt = now + 2_000_000
                                maxInputAge = 0
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (failure: Exception) { fail(failure); delay(10) }
                        if (progress) yield() else delay(options.codecIdlePollMs)
                    }
                }
            } finally {
                reset("CLOSE"); lease?.close(); pool.close()
                log.write(TAG, "session=${id.value} released submitted=$submitted dropped=$dropped", null)
            }
        }
    }

    companion object { const val TAG = "XCastRealtimeAudio" }
}
