package com.echo.xcast.api

import java.io.InputStream

/** Finite, immutable image/artwork data. Streams and native handles use separate transports. */
fun interface MediaResourceResolver {
    fun acquire(id: MediaResourceId): MediaResourceLease
    companion object {
        val NONE = MediaResourceResolver { error("Media resource unavailable: ${it.value}") }
    }
}

interface MediaResourceLease : AutoCloseable {
    val id: MediaResourceId
    val mimeType: String
    val sizeBytes: Int
    fun openStream(): InputStream
    override fun close()
}

interface MediaResourceRegistry : MediaResourceResolver {
    /** Caller owns the returned lease until the receiving session has accepted the resource. */
    fun register(bytes: ByteArray, mimeType: String): MediaResourceLease
}

fun MediaItem.resourceIds(): Set<MediaResourceId> = listOfNotNull(
    (input as? MediaInput.Image)?.resource,
    (presentationMetadata.artwork as? MediaInput.Image)?.resource,
).toSet()

/** No network IO; explicit kinds take precedence over URL hints. */
fun MediaItem.resolvedKind(): MediaKind {
    if (kind != MediaKind.UNKNOWN) return kind
    val mimeKind = MediaItem.kindFromMime(mimeType)
    if (mimeKind != MediaKind.UNKNOWN) return mimeKind
    if (input is MediaInput.Image) return MediaKind.IMAGE
    return when (uri.substringBefore('?').substringBefore('#').substringAfterLast('.').lowercase()) {
        "jpg", "jpeg", "png", "webp" -> MediaKind.IMAGE
        "mp3", "aac", "m4a", "wav" -> MediaKind.AUDIO
        "mp4", "m4v", "m3u8", "ts" -> MediaKind.VIDEO
        else -> MediaKind.UNKNOWN
    }
}
