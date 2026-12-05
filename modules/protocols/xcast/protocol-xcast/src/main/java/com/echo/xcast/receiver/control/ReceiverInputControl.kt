package com.echo.xcast.receiver.control

import java.net.InetSocketAddress

/** Optional control extension. Implementations own their resources, never a media lease. */
internal interface ReceiverInputControl : AutoCloseable {
    suspend fun open(peer: InetSocketAddress): Int
    fun invalidate()
    override fun close()
}
