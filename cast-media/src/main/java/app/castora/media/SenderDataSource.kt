package app.castora.media

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import app.castora.core.SenderResources

/** A virtual URL is resolved by its sending session. CDN URLs keep the receiver's normal DNS and redirect policy. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class SenderDataSource(private val source: SenderResources, private val network: DataSource.Factory) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var current: DataSource? = null
    override fun addTransferListener(listener: TransferListener) { listeners.add(listener) }
    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri.toString()
        val host = dataSpec.uri.host?.removeSurrounding("[", "]")?.lowercase().orEmpty()
        val http = dataSpec.uri.scheme == "http" || dataSpec.uri.scheme == "https"
        val senderLocal = http && (host == "localhost" || host.endsWith(".localhost") || host == "::1" ||
            (host.startsWith("127.") && host.all { it.isDigit() || it == '.' }))
        if (!SenderResources.handles(uri) && !senderLocal) {
            val direct = network.createDataSource()
            current = direct
            listeners.forEach(direct::addTransferListener)
            try {
                return direct.open(dataSpec)
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                if (!http || e.responseCode !in setOf(401,403)) throw e
                direct.close()
            }
        }
        val supplied = ByteArrayDataSource(source.read(uri, dataSpec.position, dataSpec.length))
        current = supplied
        listeners.forEach(supplied::addTransferListener)
        return supplied.open(DataSpec(dataSpec.uri))
    }
    override fun getUri(): Uri? = current?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders.orEmpty()
    override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(current).read(buffer, offset, length)
    override fun close() { current?.close(); current = null }
    companion object {
        fun factory(source: SenderResources, network: DataSource.Factory) = DataSource.Factory { SenderDataSource(source, network) }
    }
}
