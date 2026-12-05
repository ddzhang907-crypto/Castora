package app.castora.media

import android.net.Uri
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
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
        val virtual = SenderResources.handles(uri)
        val input = if (virtual) ByteArrayDataSource(source.read(uri, dataSpec.position, dataSpec.length))
                    else network.createDataSource()
        current = input
        listeners.forEach(input::addTransferListener)
        return input.open(if (virtual) DataSpec(dataSpec.uri) else dataSpec)
    }
    override fun getUri(): Uri? = current?.uri
    override fun read(buffer: ByteArray, offset: Int, length: Int) = checkNotNull(current).read(buffer, offset, length)
    override fun close() { current?.close(); current = null }
    companion object {
        fun factory(source: SenderResources, network: DataSource.Factory) = DataSource.Factory { SenderDataSource(source, network) }
    }
}
