package com.echo.xcast.wire.adaptive

import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaNegotiation
import com.echo.xcast.wire.MediaSelection
import com.echo.xcast.wire.VideoMode

enum class VideoPreference { BALANCED, DETAIL, SMOOTH }

/** Ordered product choices. Nominal rates are XCast defaults, not codec minimums. */
enum class VideoTierSpec(val width: Int, val height: Int, val fps: Int, val nominal: Int, val floor: Int) {
    UHD60(3840, 2160, 60, 32_000_000, 16_000_000),
    UHD30(3840, 2160, 30, 20_000_000, 10_000_000),
    QHD60(2560, 1440, 60, 14_000_000, 7_000_000),
    QHD30(2560, 1440, 30, 8_000_000, 4_000_000),
    FHD60(1920, 1080, 60, 8_000_000, 4_000_000),
    FHD30(1920, 1080, 30, 5_000_000, 2_500_000),
    HD60(1280, 720, 60, 4_000_000, 2_500_000),
    HD30(1280, 720, 30, 2_500_000, 1_200_000);

    fun fit(w: Int, h: Int): Pair<Int, Int> {
        val scale = minOf(width.toDouble() / maxOf(w, h), height.toDouble() / minOf(w, h), 1.0)
        return kotlin.math.ceil(w * scale - 1e-9).toInt() to kotlin.math.ceil(h * scale - 1e-9).toInt()
    }
}

object VideoTiers {
    /** Offer native alignment and a macroblock-aligned alternative for the peer decoder. */
    fun captureSizes(width: Int, height: Int, widthAlignment: Int, heightAlignment: Int): List<Pair<Int, Int>> {
        require(width > 0 && height > 0 && widthAlignment > 0 && heightAlignment > 0)
        fun commonAlignment(a: Int, b: Int): Int {
            var x = a; var y = b
            while (y != 0) { val remainder = x % y; x = y; y = remainder }
            return a / x * b
        }
        val aw = commonAlignment(widthAlignment, 2); val ah = commonAlignment(heightAlignment, 2)
        val alignments = listOf(aw to ah, commonAlignment(aw, 16) to commonAlignment(ah, 16)).distinct()
        val bounds = listOf(3840 to 2160, 2560 to 1440, 1920 to 1080, 1280 to 720)
        return listOf(width to height, height to width).flatMap { (w, h) ->
            bounds.flatMap { (longEdge, shortEdge) ->
                val scale = minOf(longEdge.toDouble() / maxOf(w, h), shortEdge.toDouble() / minOf(w, h), 1.0)
                // Avoid snapping 853.9999999999999 down to 852 on an even-aligned codec.
                val fittedWidth = kotlin.math.floor(w * scale + 1e-9).toInt()
                val fittedHeight = kotlin.math.floor(h * scale + 1e-9).toInt()
                alignments.map { (x, y) -> fittedWidth / x * x to fittedHeight / y * y }
            }
        }.filter { (w, h) -> w >= 16 && h >= 16 }.distinct()
    }

    fun qualityFloor(tier: MediaSelection): Int {
        val spec = requireNotNull(tier.tier)
        val floor = if (tier.encoder.mime == "video/hevc") when (spec) {
            VideoTierSpec.UHD60 -> 10_000_000
            VideoTierSpec.UHD30 -> 6_000_000
            VideoTierSpec.QHD60 -> 5_000_000
            VideoTierSpec.QHD30 -> 3_000_000
            else -> spec.floor
        } else spec.floor
        return (floor.toLong() * tier.encoder.width * tier.encoder.height / (spec.width * spec.height)).toInt()
            .coerceIn(maxOf(tier.encoder.minBitrate, tier.decoder.minBitrate), minOf(tier.encoder.maxBitrate, tier.decoder.maxBitrate))
    }
    fun level(width: Int, height: Int, fps: Int, mime: String = "video/avc"): Int {
        if (mime == "video/hevc") {
            val pixels = width.toLong() * height
            return when {
                pixels <= 2_228_224 && pixels * fps <= 66_846_720 -> 120
                pixels <= 2_228_224 && pixels * fps <= 133_693_440 -> 123
                pixels <= 8_912_896 && pixels * fps <= 267_386_880 -> 150
                else -> 153
            }
        }
        val blocks = ((width + 15) / 16) * ((height + 15) / 16)
        val rate = blocks * fps
        return when {
            blocks <= 3600 && rate <= 108000 -> 31
            blocks <= 5120 && rate <= 216000 -> 32
            blocks <= 8192 && rate <= 245760 -> 40
            blocks <= 8704 && rate <= 522240 -> 42
            blocks <= 36864 && rate <= 983040 -> 51
            else -> 52
        }
    }
    fun legacy(mode: VideoMode) = mode.mime == "video/avc" && maxOf(mode.width, mode.height) <= 1280 &&
        minOf(mode.width, mode.height) <= 720 && mode.fps <= 30 && mode.level == 31

    fun ladder(sender: MediaCapabilities, receiver: MediaCapabilities, width: Int, height: Int,
        preference: VideoPreference = VideoPreference.BALANCED): List<MediaSelection> {
        val start = when (preference) {
            VideoPreference.DETAIL -> VideoTierSpec.UHD60
            VideoPreference.BALANCED -> VideoTierSpec.FHD30
            VideoPreference.SMOOTH -> VideoTierSpec.HD60
        }
        var selectedMime: String? = null
        return VideoTierSpec.entries.drop(start.ordinal).mapNotNull { spec ->
            val smaller = when (spec.width) { 3840 -> 2560 to 1440; 2560 -> 1920 to 1080; 1920 -> 1280 to 720; else -> null }
            if (smaller != null && maxOf(width, height) <= smaller.first && minOf(width, height) <= smaller.second)
                return@mapNotNull null
            val (w, h) = spec.fit(width, height)
            val candidates = sender.copy(video = sender.video.filter {
                (selectedMime == null || it.mime == selectedMime) && it.fps == spec.fps && it.width <= w && it.height <= h && it.width >= w * .98 && it.height >= h * .98
            })
            MediaNegotiation.selectDisplay(candidates, receiver, width, height)?.let {
                selectedMime = it.encoder.mime
                val high = minOf(it.encoder.maxBitrate, it.decoder.maxBitrate)
                val low = maxOf(it.encoder.minBitrate, it.decoder.minBitrate)
                val nominal = if (it.encoder.mime == "video/hevc") when (spec) {
                    VideoTierSpec.UHD60 -> 20_000_000
                    VideoTierSpec.UHD30 -> 12_000_000
                    VideoTierSpec.QHD60 -> 10_000_000
                    VideoTierSpec.QHD30 -> 6_000_000
                    else -> spec.nominal
                } else spec.nominal
                it.copy(bitrate = nominal.coerceIn(low, high), tier = spec)
            }
        }.distinctBy { listOf(it.encoder.width, it.encoder.height, it.encoder.fps, it.encoder.level, it.encoder.mime) }
    }
}

data class MediaLoad(val sampledAtUs: Long, val targetBitrate: Int, val encodedBitrate: Long,
    val producedFrames: Int, val queueAgeUs: Long, val decodeQueueUs: Long,
    val lossPercent: Double, val feedbackAgeUs: Long, val networkBudget: Int = targetBitrate,
    val networkCongested: Boolean = true, val networkHealthy: Boolean = true,
    val adaptationReady: Boolean = true, val encoderUnresponsive: Boolean = false,
    val validatedBitrate: Int = targetBitrate, val receiverCongested: Boolean = false, val receiverQueueUs: Long = 0,
    val admissionRejects: Long = 0, val expiredFrames: Long = 0, val chainRecoveries: Long = 0,
    val decodedFrames: Long = 0, val playbackFresh: Boolean = false, val startup: Boolean = false,
    val rateSettling: Boolean = false, val feedbackSerial: Long = 0,
    val expectedPackets: Long = 0, val receivedPackets: Long = 0,
    val rateReducedAtUs: Long = Long.MIN_VALUE, val healthAvailable: Boolean = false,
    val jitterUs: Long = Long.MAX_VALUE, val networkExcessUs: Long = Long.MAX_VALUE,
    val rttUs: Long? = null, val minimumRttUs: Long? = null,
    val capacityBps: Long = 0, val capacityAtUs: Long = Long.MIN_VALUE,
    val playbackSerial: Long = 0, val playbackWindowMs: Long = 0)

data class TierDecision(val index: Int, val bitrate: Int, val reason: String)
data class TierRatePolicy(val observing: Boolean = false, val reductionId: Long = Long.MIN_VALUE,
    val recoveryAllowed: Boolean = false, val ceiling: Int = Int.MAX_VALUE,
    val constrainNetwork: Boolean = true)

/** Survives orientation/preferences and codec generations, but not a new cast. */
class TierSession {
    var upgradeUsed = false
    var lastDownUs = Long.MIN_VALUE
    var downCapacityBps = 0L
}
