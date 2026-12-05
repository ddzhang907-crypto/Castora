package com.echo.xcast.sender.media

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Size
import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream

class AndroidMediaCatalog(private val context: Context) : MediaCatalog {
    private val resolver get() = context.contentResolver
    override suspend fun list(kind: MediaKind, offset: Int, limit: Int): List<MediaEntry> = withContext(Dispatchers.IO) {
        require(offset >= 0 && limit in 1..100)
        val collection = when (kind) {
            MediaKind.VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            MediaKind.MUSIC -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            MediaKind.PHOTO -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val columns = arrayOf("_id", "_display_name", "mime_type", "bucket_display_name")
            .let { if (kind == MediaKind.VIDEO) it + "duration" else it }
            .let { if (kind == MediaKind.MUSIC) arrayOf("_id", "_display_name", "mime_type", "album", "artist", "duration") else it }
        resolver.query(collection, columns, null, null, "date_added DESC, _id DESC")?.use { cursor ->
            buildList {
                if (offset > 0) cursor.moveToPosition(offset - 1)
                while (size < limit && cursor.moveToNext()) {
                    ensureActive()
                    fun value(name: String) = cursor.getColumnIndex(name).takeIf { it >= 0 }?.let { cursor.getString(it) }.orEmpty()
                    add(MediaEntry(ContentUris.withAppendedId(collection, cursor.getLong(0)).toString(),
                        value("_display_name"), value("mime_type"), kind, value("duration").toLongOrNull() ?: 0,
                        value("artist"), value(if (kind == MediaKind.MUSIC) "album" else "bucket_display_name")))
                }
            }
        }.orEmpty()
    }
    override suspend fun inspect(uri: String, kind: MediaKind): MediaEntry = withContext(Dispatchers.IO) {
        val source = Uri.parse(uri)
        require(source.scheme == "content") { "请选择手机中的文件" }
        var title = "未命名"
        var timestamp = 0L
        // Ask each provider for its supported columns: picker URIs and SAF documents differ.
        resolver.query(source, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                fun value(name: String) = cursor.getColumnIndex(name).takeIf { it >= 0 }
                    ?.let { cursor.getString(it) }
                title = value(OpenableColumns.DISPLAY_NAME) ?: title
                timestamp = listOf(
                    value(MediaStore.MediaColumns.DATE_TAKEN)?.toLongOrNull() ?: 0,
                    value(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.toLongOrNull() ?: 0,
                    (value(MediaStore.MediaColumns.DATE_MODIFIED)?.toLongOrNull() ?: 0) * 1000,
                    (value(MediaStore.MediaColumns.DATE_ADDED)?.toLongOrNull() ?: 0) * 1000
                ).firstOrNull { it > 0 } ?: 0
            }
        }
        val mime = resolver.getType(source).orEmpty()
        require(mime.startsWith(when (kind) { MediaKind.VIDEO -> "video/"; MediaKind.MUSIC -> "audio/"; MediaKind.PHOTO -> "image/" })) { "文件类型不匹配" }
        var duration = 0L; var artist = ""; var album = ""
        if (kind != MediaKind.PHOTO) runCatching {
            MediaMetadataRetriever().use { reader ->
                reader.setDataSource(context, source)
                duration = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                artist = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty()
                album = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
            }
        }
        MediaEntry(uri, title, mime, kind, duration, artist, album, timestamp)
    }
    override suspend fun thumbnail(item: MediaEntry): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            if (item.kind == MediaKind.MUSIC) MediaMetadataRetriever().use {
                it.setDataSource(context, Uri.parse(item.uri))
                it.embeddedPicture?.takeIf { bytes -> bytes.size <= 4 * 1024 * 1024 }?.let { bytes ->
                    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                    options.inSampleSize = (maxOf(options.outWidth, options.outHeight) / 320).coerceAtLeast(1)
                    options.inJustDecodeBounds = false
                    val bitmap = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return@let null
                    try { ByteArrayOutputStream().also { output -> bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output) }.toByteArray() }
                    finally { bitmap.recycle() }
                }
            } else {
                val uri = Uri.parse(item.uri)
                val bitmap = try { resolver.loadThumbnail(uri, Size(320, 320), null) }
                catch (failure: Exception) {
                    if (item.kind != MediaKind.PHOTO) throw failure
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                        val scale = (320f / maxOf(info.size.width, info.size.height)).coerceAtMost(1f)
                        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
                            (info.size.height * scale).toInt().coerceAtLeast(1))
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    }
                }
                try { ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray() }
                finally { bitmap.recycle() }
            }
        }.getOrNull()
    }
}
