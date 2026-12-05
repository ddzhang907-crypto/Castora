package app.castora.media

import androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistParserFactory
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParserFactory
import androidx.media3.exoplayer.upstream.ParsingLoadable
import java.io.ByteArrayOutputStream
import java.io.IOException

/** Applies the active sender's URI syntax to manifests from either HTTP or the reverse channel. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SourcePlaylistParser(private val prepare: (ByteArray) -> ByteArray?) : HlsPlaylistParserFactory {
    private val standard = DefaultHlsPlaylistParserFactory()

    override fun createPlaylistParser() = wrap(standard.createPlaylistParser())
    override fun createPlaylistParser(multivariantPlaylist: HlsMultivariantPlaylist, previousMediaPlaylist: HlsMediaPlaylist?) =
        wrap(standard.createPlaylistParser(multivariantPlaylist, previousMediaPlaylist))

    private fun wrap(parser: ParsingLoadable.Parser<HlsPlaylist>) = ParsingLoadable.Parser<HlsPlaylist> { uri, input ->
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (bytes.size() + count > 4 * 1024 * 1024) throw IOException("HLS playlist too large")
            bytes.write(buffer, 0, count)
        }
        val manifest = prepare(bytes.toByteArray()) ?: throw IOException("Invalid sender playlist")
        parser.parse(uri, manifest.inputStream())
    }
}
