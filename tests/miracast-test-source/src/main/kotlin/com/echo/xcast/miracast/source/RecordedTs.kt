package com.echo.xcast.miracast.source

import com.echo.xcast.media.ts.*
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import kotlin.math.abs

data class ReplayEntry(val offset: Long, val size: Int, val atUs: Long)
data class Recording(val file: File, val sha256: String, val video: TsFormat, val audio: TsFormat?,
    val mode: VideoMode, val entries: List<ReplayEntry>, val timing: String) {
    fun config(base: SourceConfig = SourceConfig(source = MediaSource.RECORDING)): SourceConfig {
        val audioMode = when (audio?.mime) { null -> AudioMode.NONE; "audio/raw" -> AudioMode.LPCM; else -> AudioMode.AAC }
        require(audio == null || audio.sampleRate == 48000 && audio.channels == 2) { "Current source negotiates 48kHz stereo; recording is ${audio?.sampleRate}/${audio?.channels}" }
        return base.copy(source = MediaSource.RECORDING, video = mode, audio = audioMode, avcProfile = video.profile,
            avcLevel = video.level, recordingPath = file.absolutePath)
    }
}

object RecordedTs {
    fun inspect(file: File, timingFile: File? = null, mode: VideoMode? = null): Recording {
        require(file.isFile && file.length() in 188..256L * 1024 * 1024 && file.length() % 188 == 0L) { "Expected 188-byte TS, at most 256MiB" }
        val digest = MessageDigest.getInstance("SHA-256")
        val formats = linkedMapOf<Int, TsFormat>()
        val extractor = TsDemuxer { if (it is TsEvent.Format) formats[it.value.pid] = it.value }
        val pcr = mutableListOf<Pair<Long, Long>>()
        var pcrPid: Int? = null; var previous: Long? = null; var clock = 0L; var pcrUsable = true
        var offset = 0L
        file.inputStream().buffered().use { input ->
            val packet = ByteArray(188)
            while (true) {
                var got = 0
                while (got < 188) { val n = input.read(packet, got, 188 - got); if (n < 0) break; got += n }
                if (got == 0) break
                require(got == 188 && packet[0] == 0x47.toByte()) { "Invalid TS packet at $offset" }
                digest.update(packet)
                if (offset < 8L * 1024 * 1024) extractor.feed(packet)
                TsPackets.pcr(packet)?.let { point ->
                    if (pcrPid == null) pcrPid = point.pid
                    if (point.pid == pcrPid) {
                        val ticks = point.ticks27Mhz; val last = previous
                        if (last != null) {
                            val wrap = (1L shl 33) * 300
                            val delta = Math.floorMod(ticks - last + wrap / 2, wrap) - wrap / 2
                            if (delta < 0 || delta > 60L * 27_000_000) pcrUsable = false else clock += delta
                        }
                        previous = ticks; pcr += offset to clock / 27
                    }
                }
                offset += 188
            }
        }
        extractor.finish()
        val hash = digest.digest().joinToString("") { "%02x".format(it) }
        val video = requireNotNull(formats.values.firstOrNull { it.mime == "video/avc" }) { "No usable AVC SPS/PPS in first 8MiB" }
        require(video.profile in setOf(66, 100)) { "Recording AVC profile ${video.profile} is outside WFD source support" }
        val selected = mode?.also { require(it.width == video.width && it.height == video.height) { "Selected mode disagrees with recorded SPS" } }
            ?: VideoMode.entries.firstOrNull { it.width == video.width && it.height == video.height && video.frameRate?.let { fps -> abs(it.fps - fps) < 0.2 } == true }
            ?: error("Recording has no unambiguous WFD frame rate; provide an explicit video mode")
        val replayIndex = file.resolveSibling(file.nameWithoutExtension + ".replay.json")
        val captureMetadata = file.resolveSibling(file.nameWithoutExtension + ".json")
        val index = timingFile ?: replayIndex.takeIf { it.isFile } ?: captureMetadata.takeIf {
            // A sibling JSON may be fixture provenance rather than an arrival index.
            it.isFile && it.length() <= 32 * 1024 * 1024 &&
                runCatching { Json.parseToJsonElement(it.readText()).jsonObject.containsKey("packets") }.getOrDefault(false)
        }
        val entries = if (index != null) readIndex(index, hash, file.length()) else {
            require(pcrUsable && pcr.size >= 2 && pcr.last().second > pcr.first().second) { "No continuous PCR clock; provide a recording arrival index" }
            val rows = mutableListOf<ReplayEntry>(); var i = 0; var at = 0L
            while (at < file.length()) {
                while (i < pcr.size - 2 && pcr[i + 1].first <= at) i++
                val a = pcr[i]; val b = pcr[i + 1]
                val time = a.second + (at - a.first) * (b.second - a.second) / (b.first - a.first)
                val size = minOf(1316L, file.length() - at).toInt()
                rows += ReplayEntry(at, size, time); at += size
            }
            val origin = rows.first().atUs; rows.map { it.copy(atUs = it.atUs - origin) }
        }
        return Recording(file, hash, video, formats.values.firstOrNull { it.mime.startsWith("audio/") }, selected, entries,
            index?.absolutePath ?: "PCR")
    }
    private fun readIndex(file: File, sha: String, length: Long): List<ReplayEntry> {
        require(file.length() <= 32 * 1024 * 1024) { "Replay index exceeds 32MiB" }
        val json = Json.parseToJsonElement(file.readText()).jsonObject
        require(json.getValue("sha256").jsonPrimitive.content == sha) { "Recording/index SHA256 mismatch" }
        json["version"]?.let { require(it.jsonPrimitive.int == 1) }
        var offset = 0L; var previous = Long.MIN_VALUE
        val entries = json.getValue("packets").jsonArray.map { value ->
            val row = value.jsonObject
            val start = row.getValue("offset").jsonPrimitive.long; val size = row.getValue("size").jsonPrimitive.int
            val time = row.getValue("arrival_us").jsonPrimitive.long
            require(start == offset && size in 188..65535 && size % 188 == 0 && start + size <= length && time >= previous) { "Invalid replay record bounds/timing" }
            offset += size; previous = time
            ReplayEntry(start, size, time)
        }
        require(entries.isNotEmpty() && offset == length) { "Replay index does not cover TS" }
        val origin = entries.first().atUs
        return entries.map { it.copy(atUs = it.atUs - origin) }
    }
}

interface RawTsProducer : MediaProducer {
    suspend fun runTs(output: suspend (ByteArray) -> Unit)
}
class RecordedTsProducer(private val recording: Recording, private val log: (String, String) -> Unit = { _, _ -> }) : RawTsProducer {
    override val preparedMedia get() = PreparedMediaInfo(AvcVideoInfo(recording.video.width, recording.video.height,
        recording.video.profile, recording.video.level, recording.video.frameRate), recording.config().audio)
    @Volatile private var paused = false
    override suspend fun prepare() {
        val sha = MessageDigest.getInstance("SHA-256")
        recording.file.inputStream().use { input -> val b = ByteArray(65536); while (true) { val n = input.read(b); if (n < 0) break; sha.update(b, 0, n) } }
        check(sha.digest().joinToString("") { "%02x".format(it) } == recording.sha256) { "Recording changed after inspection" }
    }
    override suspend fun run(output: (EncodedAccessUnit) -> Unit): Unit = error("Raw recording must bypass the TS muxer")
    override suspend fun runTs(output: suspend (ByteArray) -> Unit) {
        var origin = monotonicUs()
        RandomAccessFile(recording.file, "r").use { input ->
            for (row in recording.entries) {
                currentCoroutineContext().ensureActive()
                while (paused) { val before = monotonicUs(); delay(10); origin += monotonicUs() - before }
                val remaining = origin + row.atUs - monotonicUs()
                if (remaining > 0) delay((remaining + 999) / 1000)
                val bytes = ByteArray(row.size); input.seek(row.offset); input.readFully(bytes); output(bytes)
            }
        }
        log("recording_eof", "sha256=${recording.sha256} bytes=${recording.file.length()}")
    }
    override fun requestIdr() { log("recording_idr_request", "preserve TS; waiting for the next recorded IDR") }
    override fun pause(value: Boolean) { paused = value }
    override fun close() {}
}
