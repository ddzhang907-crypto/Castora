package app.castora.media

import android.media.*
import android.util.Log
import android.view.Surface
import app.castora.core.LiveFormat
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** A single owner drives the codecs. A slow device backpressures the sender through a bounded ingress queue. */
internal class LiveDecoder(
    private val onVideo: (Int, Int) -> Unit,
    private val onAudio: () -> Unit,
    private val onError: () -> Unit,
) {
    private data class Packet(val format: LiveFormat, val bytes: ByteArray, val pts: Long, val rate: Int, val channels: Int)
    private val queue = ArrayBlockingQueue<Packet>(96)
    private val queuedBytes = AtomicLong()
    private val running = AtomicBoolean(true)
    private val reset = AtomicBoolean()
    val playedMs = AtomicLong()
    @Volatile var gain = 1f
    private var appliedGain = -1f
    private var sinkBase = 0L
    private var lastHead = 0L
    private var frames = 0L
    @Volatile var surface: Surface? = null
    private var video: MediaCodec? = null
    private var audio: MediaCodec? = null
    private var speaker: AudioTrack? = null
    private var config: ByteArray? = null
    private var configuredSurface: Surface? = null
    private var audioType: LiveFormat? = null
    private var audioRate = 0
    private var audioChannels = 0
    private var hasPicture = false
    private var hasSound = false
    private var width = 1280
    private var height = 720
    private var waitForIdr = true
    private val startupFrames = AvcStartupFrames()
    private val worker = Thread(::decode, "Castora live decoder").apply { start() }

    fun offer(format: LiveFormat, source: ByteBuffer, pts: Long, rate: Int, channels: Int): Boolean {
        if (!running.get()) return false
        val size = source.remaining()
        if (size !in 1..4_194_304) return false
        if (queuedBytes.addAndGet(size.toLong()) > 8_388_608) {
            queuedBytes.addAndGet(-size.toLong())
            return false
        }
        val bytes = ByteArray(size)
        source.get(bytes)
        if (queue.offer(Packet(format, bytes, pts, rate, channels))) return true
        queuedBytes.addAndGet(-size.toLong())
        return false
    }
    fun flush() { reset.set(true) }
    fun close() { running.set(false); worker.interrupt() }
    fun awaitClosed() { worker.join(2500) }
    private fun sampleHead() {
        val track = speaker ?: return
        val head = track.playbackHeadPosition.toLong() and 0xffffffffL
        frames += (head - lastHead) and 0xffffffffL
        lastHead = head
        playedMs.set(sinkBase + frames * 1000 / track.sampleRate)
        if (appliedGain != gain) { appliedGain = gain; track.setVolume(appliedGain) }
    }
    private fun drainQueue() {
        while (true) {
            val p = queue.poll() ?: break
            queuedBytes.addAndGet(-p.bytes.size.toLong())
        }
    }
    private fun decode() {
        try {
            while (running.get()) {
                if (reset.getAndSet(false)) {
                    drainQueue()
                    startupFrames.clear()
                    video?.release(); video = null
                    audio?.release(); audio = null
                    sampleHead(); speaker?.release(); speaker = null
                    waitForIdr = true; hasPicture = false; hasSound = false
                }
                updateVideoSurface()
                val p = queue.poll(10, TimeUnit.MILLISECONDS)
                if (p != null) {
                    queuedBytes.addAndGet(-p.bytes.size.toLong())
                    when (p.format) {
                        LiveFormat.AvcConfig -> {
                            if (config?.contentEquals(p.bytes) != true) {
                                startupFrames.clear()
                                config = p.bytes; video?.release(); video = null; waitForIdr = true
                                Log.d("CastoraLive", "AVC configuration received")
                            }
                        }
                        LiveFormat.Avc -> videoPacket(p)
                        LiveFormat.Pcm16 -> writePcm(ByteBuffer.wrap(p.bytes), p.rate, p.channels)
                        else -> audioPacket(p)
                    }
                }
                video?.let { drain(it, true) }
                audio?.let { drain(it, false) }
                sampleHead()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: RuntimeException) {
            if (running.get()) onError()
        } catch (_: java.io.IOException) {
            if (running.get()) onError()
        } finally {
            running.set(false)
            drainQueue()
            startupFrames.clear()
            try { video?.release() } finally { try { audio?.release() } finally { speaker?.release() } }
        }
    }
    private fun create(mime: String, format: MediaFormat, target: Surface?): MediaCodec {
        val codec = MediaCodec.createDecoderByType(mime)
        try { codec.configure(format, target, null, 0); codec.start(); return codec }
        catch (error: Exception) { codec.release(); throw error }
    }
    private fun updateVideoSurface() {
        val target = surface?.takeIf { it.isValid }
        if (target !== configuredSurface) {
            video?.release(); video = null; configuredSurface = target; waitForIdr = true
            hasPicture = false
        }
        if (target != null && !startupFrames.isEmpty &&
            !startupFrames.drain { bytes, pts -> submitVideo(bytes, pts, target) }) {
            waitForIdr = true
        }
    }
    private fun videoPacket(p: Packet) {
        val target = configuredSurface
        if (target == null || !target.isValid) {
            if (config != null) startupFrames.offer(p.bytes, p.pts)
            return
        }
        submitVideo(p.bytes, p.pts, target)
    }
    private fun submitVideo(bytes: ByteArray, pts: Long, target: Surface) {
        val csd = config ?: return
        if (waitForIdr) {
            if (!hasAvcIdr(bytes)) return
            waitForIdr = false
        }
        val codec = video ?: create(MediaFormat.MIMETYPE_VIDEO_AVC,
            MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(csd))
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4_194_304)
            }, target).also { video = it }
        input(codec, bytes, pts, true)
    }
    private fun audioPacket(p: Packet) {
        if (p.rate !in 8000..192000 || p.channels !in 1..2) return
        val mime = MediaFormat.MIMETYPE_AUDIO_AAC
        if (audioType != p.format || audioRate != p.rate || audioChannels != p.channels) {
            audio?.release(); audio = null
            audioType = p.format; audioRate = p.rate; audioChannels = p.channels
        }
        val codec = audio ?: create(mime, MediaFormat.createAudioFormat(mime, p.rate, p.channels).apply {
            val csd = audioConfig(p.format, p.rate, p.channels)
            setByteBuffer("csd-0", ByteBuffer.wrap(csd))
        }, null).also { audio = it }
        input(codec, p.bytes, p.pts, false)
    }
    private fun input(codec: MediaCodec, bytes: ByteArray, pts: Long, picture: Boolean) {
        var index = codec.dequeueInputBuffer(0)
        while (index < 0 && running.get()) {
            drain(codec, picture)
            index = codec.dequeueInputBuffer(5_000)
        }
        if (index < 0) return
        val input = checkNotNull(codec.getInputBuffer(index))
        check(input.capacity() >= bytes.size)
        input.clear(); input.put(bytes)
        codec.queueInputBuffer(index, 0, bytes.size, pts, 0)
    }
    private fun drain(codec: MediaCodec, picture: Boolean) {
        val info = MediaCodec.BufferInfo()
        while (running.get()) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (picture) {
                    val f = codec.outputFormat
                    width = if (f.containsKey("crop-right")) f.getInteger("crop-right")-f.getInteger("crop-left")+1 else f.getInteger(MediaFormat.KEY_WIDTH)
                    height = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom")-f.getInteger("crop-top")+1 else f.getInteger(MediaFormat.KEY_HEIGHT)
                    hasPicture = false
                }
                continue
            }
            if (index < 0) return
            if (picture) {
                val show = info.size > 0 && configuredSurface?.isValid == true
                if (show) codec.releaseOutputBuffer(index, System.nanoTime())
                else codec.releaseOutputBuffer(index, false)
                if (show && !hasPicture) {
                    hasPicture = true
                    Log.d("CastoraLive", "First video frame submitted to surface")
                    onVideo(width,height)
                }
            } else {
                val f = codec.outputFormat
                val data = codec.getOutputBuffer(index)
                if (info.size > 0 && data != null) {
                    data.position(info.offset); data.limit(info.offset + info.size)
                    writePcm(data,f.getInteger(MediaFormat.KEY_SAMPLE_RATE),f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                }
                codec.releaseOutputBuffer(index, false)
            }
        }
    }
    private fun writePcm(bytes: ByteBuffer, rate: Int, channels: Int) {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        var track = speaker
        if (track == null || track.sampleRate != rate || track.channelCount != channels) {
            sampleHead()
            track?.release()
            val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(mask).build()
            track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
                .setAudioFormat(fmt).setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(rate,mask,AudioFormat.ENCODING_PCM_16BIT),rate*channels/10)).build()
            sinkBase = playedMs.get(); frames = 0; lastHead = 0
            appliedGain = gain; track.setVolume(appliedGain)
            track.play(); speaker = track
        }
        while (running.get() && !reset.get() && bytes.hasRemaining()) {
            val written = track.write(bytes,bytes.remaining(),AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0)
            if (written == 0) Thread.sleep(3)
            else if (!hasSound) {
                hasSound = true
                Log.d("CastoraLive", "Audio output started")
                onAudio()
            }
        }
    }
    private fun audioConfig(format: LiveFormat, rate: Int, channels: Int): ByteArray {
        val index = listOf(96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000).indexOf(rate)
        require(index >= 0)
        if (format == LiveFormat.AacEld) {
            // Escaped audio object type 39, sample index, channel configuration, ELD flags and terminator.
            val bits = (31L shl 27) or (7L shl 21) or (index.toLong() shl 17) or
                (channels.toLong() shl 13) or (1L shl 12)
            return ByteBuffer.allocate(4).putInt(bits.toInt()).array()
        }
        return byteArrayOf(((2 shl 3) or (index shr 1)).toByte(), ((index shl 7) or (channels shl 3)).toByte())
    }
}
