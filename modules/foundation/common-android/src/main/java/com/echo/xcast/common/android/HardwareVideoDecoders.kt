package com.echo.xcast.common.android

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** Shared hardware-candidate policy: platform flags on API 29+, codec names on older systems.
 * Audio does not use this policy. Admission alone does not guarantee successful playback.
 */
object HardwareVideoDecoders {
    private val regular by lazy { MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.toList() }
    private val all by lazy { MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.toList() }
    private val capabilities = java.util.concurrent.ConcurrentHashMap<String, MediaCodecInfo.CodecCapabilities>()
    private fun codecs(includeAliases: Boolean = false): List<MediaCodecInfo> = if (includeAliases) all else regular
    private fun capabilities(codec: MediaCodecInfo, mime: String): MediaCodecInfo.CodecCapabilities =
        capabilities.getOrPut("${codec.name}/$mime") { codec.getCapabilitiesForType(mime) }
    fun warmup() { codecs(); codecs(true) }
    fun isAllowed(apiLevel: Int, codecName: String, hardwareAccelerated: Boolean, softwareOnly: Boolean): Boolean =
        if (apiLevel >= 29) hardwareAccelerated && !softwareOnly
        else LegacyVideoDecoderPolicy.allowed(codecName)

    fun isAllowed(codec: MediaCodecInfo): Boolean = !codec.isEncoder &&
        if (Build.VERSION.SDK_INT >= 29) isAllowed(Build.VERSION.SDK_INT, codec.name, codec.isHardwareAccelerated, codec.isSoftwareOnly)
        else isAllowed(Build.VERSION.SDK_INT, codec.name, hardwareAccelerated = false, softwareOnly = false)

    /**
     * Check MIME and allocation size in platform order, with no software fallback.
     * H.264's visible (cropped) size need not satisfy a driver's buffer alignment.
     * Only the capability query is rounded up; configure must retain the original size/CSD.
     */
    fun findForVideo(mime: String, width: Int, height: Int): MediaCodecInfo? {
        if (!mime.startsWith("video/") || width <= 0 || height <= 0) return null
        return codecs().firstOrNull { codec ->
            isAllowed(codec) && codec.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                runCatching {
                    val caps = capabilities(codec, mime)
                    val video = caps.videoCapabilities ?: return@runCatching false
                    val alignedWidth = alignedDimension(width, video.widthAlignment) ?: return@runCatching false
                    val alignedHeight = alignedDimension(height, video.heightAlignment) ?: return@runCatching false
                    caps.isFormatSupported(MediaFormat.createVideoFormat(mime, alignedWidth, alignedHeight))
                }.getOrDefault(false)
        }
    }

    /** Exact mode query; no codec allocation, reservation, or software fallback. */
    fun supportsMode(mime: String, width: Int, height: Int, fps: Int,
        profile: Int? = null, level: Int? = null, bitrate: Int? = null): Boolean {
        if (mime !in listOf("video/avc", "video/hevc", "video/x-vnd.on2.vp9") || width <= 0 || height <= 0 || fps !in 1..60) return false
        return codecs().any { codec ->
            runCatching {
                if (!isAllowed(codec) || codec.supportedTypes.none { it.equals(mime, true) }) return@runCatching false
                val caps = capabilities(codec, mime)
                val video = caps.videoCapabilities ?: return@runCatching false
                val w = alignedDimension(width, video.widthAlignment) ?: return@runCatching false
                val h = alignedDimension(height, video.heightAlignment) ?: return@runCatching false
                val format = MediaFormat.createVideoFormat(mime, w, h).apply {
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    profile?.let { setInteger(MediaFormat.KEY_PROFILE, it) }
                    level?.let { setInteger(MediaFormat.KEY_LEVEL, it) }
                    bitrate?.let { setInteger(MediaFormat.KEY_BIT_RATE, it) }
                }
                caps.isFormatSupported(format) && video.areSizeAndRateSupported(w, h, fps.toDouble())
            }.getOrDefault(false)
        }
    }

    internal fun alignedDimension(size: Int, alignment: Int): Int? {
        if (size <= 0 || alignment <= 0) return null
        val aligned = (size.toLong() + alignment - 1) / alignment * alignment
        return aligned.takeIf { it <= Int.MAX_VALUE }?.toInt()
    }

    /** Apply the same policy to the actual player codec, including framework-listed aliases. */
    fun isAllowedName(name: String): Boolean =
        codecs(true).any { it.name == name && isAllowed(it) }
}

class HardwareVideoUnavailable(message: String) : IllegalStateException(message)
