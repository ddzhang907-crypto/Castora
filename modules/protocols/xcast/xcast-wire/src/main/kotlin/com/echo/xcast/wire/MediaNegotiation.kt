package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.VideoTierSpec
import com.echo.xcast.wire.adaptive.VideoTiers

import kotlinx.serialization.json.*

/** A measured codec candidate, not a promise that a player or free decoder exists. */
data class VideoMode(
    val codec: String, val width: Int, val height: Int, val fps: Int,
    val minBitrate: Int, val maxBitrate: Int,
    val profile: Int = 66, val level: Int = 31,
    val mime: String = "video/avc",
) {
    init {
        require(codec.isNotBlank() && codec.length <= 128)
        require(width in 16..3840 && height in 16..3840 && minOf(width, height) <= 2160)
        require(width % 2 == 0 && height % 2 == 0 && fps in 1..60)
        require(minBitrate in 500_000..64_000_000 && maxBitrate in minBitrate..64_000_000)
        require(when (mime) {
            "video/avc" -> profile == 66 && level in listOf(31, 32, 40, 42, 51, 52)
            "video/hevc" -> profile == 1 && level in listOf(120, 123, 150, 153)
            else -> false
        } && level >= VideoTiers.level(width, height, fps, mime))
    }
}

data class MediaCapabilities(val video: List<VideoMode> = emptyList(), val aacLc: Boolean = false, val opus: Boolean = false) {
    init { require(video.size <= 128) }
    fun baseline() = copy(video = video.filter {
        it.mime == "video/avc" && maxOf(it.width, it.height) <= 1920 && minOf(it.width, it.height) <= 1080 &&
            it.level in listOf(31, 32, 40, 42) && it.minBitrate <= 16_000_000
    }.take(64).map { it.copy(maxBitrate = minOf(it.maxBitrate, 16_000_000)) })
    /** Old implementations reject a capability above 6Mbps, even if they never select it. */
    fun compatible() = copy(video = baseline().video.filter { it.minBitrate <= 6_000_000 }.map {
        it.copy(maxBitrate = minOf(it.maxBitrate, 6_000_000))
    }, opus = false)
    fun supports(audio: AudioConfig?) = audio == null || when (audio.codec) {
        AudioCodec.AAC -> aacLc
        AudioCodec.OPUS -> opus
    }

    fun supports(video: VideoConfig) = this.video.any {
        it.width == video.width && it.height == video.height && it.fps == video.fps &&
            it.mime == video.mime && it.profile == video.profile && it.level == video.level && video.bitrate in it.minBitrate..it.maxBitrate
    }

    fun json(extended: Boolean = false) = buildJsonObject {
        put("video", JsonArray((if (extended) video else baseline().video).map { it.json(extended) }))
        // AAC support means the exact LC/48kHz/stereo/128kbps format was queried.
        put("aacLc48000Stereo", aacLc)
        if (opus) put("opus48000Stereo", true)
    }

    companion object {
        fun parse(body: JsonObject, extended: Boolean = false): MediaCapabilities {
            val modes = body["video"] as? JsonArray ?: error("Missing video modes")
            require(modes.size <= if (extended) 128 else 64)
            return MediaCapabilities(modes.map { element ->
                val mode = element as? JsonObject ?: error("Invalid video mode")
                VideoMode(mode.string("codec", 128), mode.int("width"), mode.int("height"), mode.int("fps"),
                    mode.int("minBitrate"), mode.int("maxBitrate"), mode.int("profile"), mode.int("level"),
                    if (extended) mode.string("mime") else "video/avc").also {
                    if (!extended) require(it.width <= 1920 && it.height <= 1920 && minOf(it.width, it.height) <= 1080 &&
                        it.maxBitrate <= 16_000_000 && it.level in listOf(31, 32, 40, 42))
                }
            }, body.boolean("aacLc48000Stereo"), body["opus48000Stereo"]?.let { body.boolean("opus48000Stereo") } ?: false)
        }
    }
}

private fun VideoMode.json(extended: Boolean) = buildJsonObject {
    if (extended) put("mime", mime)
    put("codec", codec); put("width", width); put("height", height); put("fps", fps)
    put("minBitrate", minBitrate); put("maxBitrate", maxBitrate); put("profile", profile); put("level", level)
}

data class MediaSelection(val encoder: VideoMode, val decoder: VideoMode, val bitrate: Int, val audio: Boolean,
    val tier: VideoTierSpec? = null)

object MediaNegotiation {
    // Exact mode pairs avoid advertising a rectangular range with unsupported size/rate combinations.
    val candidateSizes = listOf(1280 to 720, 720 to 1280, 854 to 480, 480 to 854, 848 to 480, 480 to 848,
        960 to 540, 540 to 960, 640 to 360, 360 to 640)

    fun selectDisplay(sender: MediaCapabilities, receiver: MediaCapabilities, width: Int, height: Int): MediaSelection? {
        require(width > 0 && height > 0)
        val aspect = width.toDouble() / height
        val compatible = sender.copy(video = sender.video.filter {
            kotlin.math.abs(it.width.toDouble() / it.height - aspect) / aspect < 0.015
        })
        return select(compatible, receiver, height > width)
    }

    fun select(sender: MediaCapabilities, receiver: MediaCapabilities, portrait: Boolean,
        audioRequested: Boolean = false): MediaSelection? = sender.video.flatMap { encoder ->
        receiver.video.mapNotNull { decoder ->
            val low = maxOf(encoder.minBitrate, decoder.minBitrate)
            val high = minOf(encoder.maxBitrate, decoder.maxBitrate)
            if (encoder.width != decoder.width || encoder.height != decoder.height || encoder.fps != decoder.fps ||
                encoder.mime != decoder.mime || encoder.profile != decoder.profile || encoder.level != decoder.level || low > high ||
                (encoder.height > encoder.width) != portrait) null
            else MediaSelection(encoder, decoder, 3_000_000.coerceIn(low, high),
                audioRequested && sender.aacLc && receiver.aacLc)
        }
    }.maxWithOrNull(compareBy<MediaSelection> { it.encoder.width * it.encoder.height }.thenBy { it.encoder.fps }.thenBy { it.encoder.mime == "video/hevc" })
}

data class VideoConfig(
    val width: Int, val height: Int, val fps: Int, val bitrate: Int,
    val ssrc: Long, val rtpTimestampBase: Long, val sps: String, val pps: String,
    val profile: Int = 66, val level: Int = 31,
    val mime: String = "video/avc", val vps: String? = null,
) {
    val payloadType get() = if (mime == "video/hevc") 100 else 96
    fun json() = buildJsonObject {
        put("mime", mime); put("profile", profile); put("level", level)
        put("width", width); put("height", height); put("fps", fps); put("bitrate", bitrate)
        put("ssrc", ssrc); put("rtpTimestampBase", rtpTimestampBase); put("payloadType", payloadType); put("clockRate", 90_000)
        put("csd", buildJsonObject { put("sps", sps); put("pps", pps); vps?.let { put("vps", it) } })
    }
}

enum class AudioCodec(val mime: String, val payloadType: Int) { AAC("audio/mp4a-latm", 97), OPUS("audio/opus", 98) }

data class AudioConfig(val ssrc: Long, val rtpTimestampBase: Long, val asc: String,
    val codec: AudioCodec = AudioCodec.AAC, val frameUs: Int = if (codec == AudioCodec.OPUS) 10_000 else 21_333) {
    fun json() = buildJsonObject {
        put("mime", codec.mime); if (codec == AudioCodec.AAC) put("profile", 2)
        put("sampleRate", 48_000)
        put("channels", 2); put("bitrate", 128_000); put("ssrc", ssrc)
        put("rtpTimestampBase", rtpTimestampBase); put("payloadType", codec.payloadType); put("clockRate", 48_000); put("csd", asc)
        if (codec == AudioCodec.OPUS) put("frameUs", frameUs)
    }
}

data class MediaConfig(val generation: Int, val udpPort: Int, val video: VideoConfig, val audio: AudioConfig? = null,
    val adaptiveBitrate: Boolean = false, val performanceTiers: Boolean = false, val realtimeV2: Boolean = false,
    val trackUpdates: Boolean = false, val congestionFeedback: Boolean = false, val shortFec: Boolean = false,
    val fecSsrc: Long = 0, val burstTolerance: Boolean = false, val fecControl: Boolean = false,
    val adaptiveTransport: Boolean = false, val extendedVideo: Boolean = false) {
    fun json() = buildJsonObject {
        put("generation", generation); put("udpPort", udpPort); put("video", video.json())
        audio?.let { put("audio", it.json()) }
        if (adaptiveBitrate) put("adaptiveBitrate", true)
        if (performanceTiers) put("performanceTiers", true)
        if (realtimeV2) put("realtimeV2", true)
        if (trackUpdates) put("trackUpdates", true)
        if (congestionFeedback) put("congestionFeedback", true)
        if (shortFec) { put("shortFec", true); put("fecSsrc", fecSsrc) }
        if (burstTolerance) put("burstTolerance", true)
        if (fecControl) put("fecControl", true)
        if (adaptiveTransport) put("adaptiveTransport", true)
        if (extendedVideo) put("extendedVideo", true)
    }

    companion object {
        fun parse(body: JsonObject): MediaConfig {
            val generation = body.int("generation", 1..Int.MAX_VALUE)
            val port = body.int("udpPort", 1..65535)
            val tiers = body["performanceTiers"]?.let { body.boolean("performanceTiers") } ?: false
            val realtime = body["realtimeV2"]?.let { body.boolean("realtimeV2") } ?: false
            require(!realtime || tiers)
            val extended = body["extendedVideo"]?.let { body.boolean("extendedVideo") } ?: false
            require(!extended || realtime)
            val maximum = if (extended) 3840 else 1920
            val maxBitrate = if (extended) 64_000_000 else 16_000_000
            val v = body.obj("video")
            val mime = v.string("mime")
            require((mime == "video/avc" || extended && mime == "video/hevc") &&
                v.int("payloadType") == (if (mime == "video/hevc") 100 else 96) && v.int("clockRate") == 90_000)
            val csd = v.obj("csd")
            val video = VideoConfig(v.int("width", 16..maximum), v.int("height", 16..maximum), v.int("fps", 1..60),
                v.int("bitrate", 500_000..maxBitrate), v.uint("ssrc", nonzero = true), v.uint("rtpTimestampBase"),
                csd.string("sps", 4096), csd.string("pps", 4096), v.int("profile"), v.int("level"), mime,
                if (mime == "video/hevc") csd.string("vps", 4096) else null)
            val checked = VideoMode("selected", video.width, video.height, video.fps, 500_000, maxBitrate, video.profile, video.level, mime)
            if (!extended) require(minOf(video.width, video.height) <= 1080 && video.level <= 42)
            require(tiers || VideoTiers.legacy(checked)) { "Extended video requires performanceTiers" }
            require(realtime || video.bitrate <= 6_000_000)
            if (mime == "video/hevc") HevcParameters.validate(video) else AvcParameters.validate(video)
            val audio = when (body["audio"]) {
                null, JsonNull -> null
                else -> body.obj("audio").let { a ->
                    val codec = AudioCodec.entries.single { it.mime == a.string("mime") }
                    require(a.int("sampleRate") == 48_000 && a.int("channels") == 2 && a.int("bitrate") == 128_000 &&
                        a.int("payloadType") == codec.payloadType && a.int("clockRate") == 48_000)
                    val asc = a.string("csd", 64)
                    val frameUs = if (codec == AudioCodec.OPUS) a.int("frameUs").also {
                        require(realtime && it in listOf(5_000, 10_000)); OpusFormat.validate(decodeCsd(asc))
                    } else 21_333.also {
                        require(a.int("profile") == 2 && decodeCsd(asc).contentEquals(byteArrayOf(0x11, 0x90.toByte())))
                    }
                    AudioConfig(a.uint("ssrc", nonzero = true), a.uint("rtpTimestampBase"), asc, codec, frameUs)
                }
            }
            require(audio == null || audio.ssrc != video.ssrc)
            fun option(name: String) = body[name]?.let { body.boolean(name) } ?: false
            val tracks = option("trackUpdates")
            val ccfb = option("congestionFeedback")
            val fec = option("shortFec")
            require(realtime || !(tracks || ccfb || fec))
            require(!ccfb || option("adaptiveBitrate"))
            require(!fec || ccfb)
            val burst = option("burstTolerance")
            val fecControl = option("fecControl")
            val transport = option("adaptiveTransport")
            require(!transport || burst && ccfb && tracks)
            require(!burst || realtime && ccfb)
            require(!fecControl || fec)
            val fecSsrc = if (fec) body.uint("fecSsrc", nonzero = true) else 0L
            require(!fec || fecSsrc != video.ssrc && fecSsrc != audio?.ssrc)
            return MediaConfig(generation, port, video, audio, option("adaptiveBitrate"), tiers, realtime, tracks, ccfb, fec, fecSsrc, burst, fecControl, transport, extended)
        }
    }

    /** The control generation advances; an unchanged track retains its SSRC and format generation. */
    fun validateUpdate(previous: MediaConfig) {
        require(trackUpdates && previous.trackUpdates && generation > previous.generation)
        require(udpPort == previous.udpPort && adaptiveBitrate == previous.adaptiveBitrate &&
            performanceTiers == previous.performanceTiers && realtimeV2 == previous.realtimeV2 &&
            congestionFeedback == previous.congestionFeedback && shortFec == previous.shortFec &&
            burstTolerance == previous.burstTolerance && fecControl == previous.fecControl && adaptiveTransport == previous.adaptiveTransport && extendedVideo == previous.extendedVideo)
        require(video != previous.video || audio != previous.audio)
        if (video != previous.video) require(video.ssrc != previous.video.ssrc && video.ssrc != previous.audio?.ssrc && video.ssrc != previous.fecSsrc)
        if (video == previous.video) require(fecSsrc == previous.fecSsrc)
        else if (shortFec) require(fecSsrc != previous.fecSsrc && fecSsrc != previous.video.ssrc && fecSsrc != previous.audio?.ssrc)
        if (audio != previous.audio && audio != null)
            require(audio.ssrc != previous.audio?.ssrc && audio.ssrc != previous.video.ssrc && audio.ssrc != previous.fecSsrc)
    }
}

data class MediaReady(val config: MediaConfig, val udpPort: Int, val feedbackSsrc: Long) {
    fun json() = buildJsonObject {
        put("config", config.json()); put("udpPort", udpPort); put("feedbackSsrc", feedbackSsrc)
    }

    companion object {
        fun parse(body: JsonObject, expected: MediaConfig): MediaReady {
            val config = MediaConfig.parse(body.obj("config"))
            require(config == expected) { "Receiver changed selected CONFIG" }
            val ssrc = body.uint("feedbackSsrc", nonzero = true)
            require(ssrc != config.video.ssrc && ssrc != config.audio?.ssrc && ssrc != config.fecSsrc)
            return MediaReady(config, body.int("udpPort", 1..65535), ssrc)
        }
    }
}

fun JsonObject.obj(key: String): JsonObject = this[key] as? JsonObject ?: error("Missing $key")
fun JsonObject.boolean(key: String): Boolean {
    val value = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(!value.isString)
    return requireNotNull(value.booleanOrNull) { "Invalid $key" }
}
fun JsonObject.int(key: String, range: IntRange = 0..Int.MAX_VALUE): Int {
    val value = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(!value.isString)
    return requireNotNull(value.intOrNull).also { require(it in range) { "Invalid $key" } }
}
fun JsonObject.uint(key: String, nonzero: Boolean = false): Long {
    val value = this[key] as? JsonPrimitive ?: error("Missing $key")
    require(!value.isString)
    return requireNotNull(value.longOrNull).also { require(it in (if (nonzero) 1L else 0L)..0xffff_ffffL) }
}

// java.util.Base64 is not available on the TV's API24 baseline. Kotlin's codec is platform independent.
internal fun decodeCsd(value: String): ByteArray = kotlin.io.encoding.Base64.decode(value)
