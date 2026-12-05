package com.echo.xcast.sender.capture

import android.content.Context
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.wire.MediaConfig
import kotlinx.coroutines.CoroutineScope

/** Optional capabilities installed by the standalone application at process startup. */
internal object ProjectionHost {
    var attachOverlay: ((Context, CoroutineScope) -> AutoCloseable)? = null
    var createInput: ((Context, CoroutineScope) -> ProjectionInput)? = null
}

internal interface ProjectionInput : AutoCloseable {
    suspend fun prepare(): Boolean
    fun invalidateGeometry()
    fun updateGeometry(config: MediaConfig, width: Int, height: Int)
    fun connect(sessionId: String, host: String, lan: LanConnection, openPort: suspend () -> Int)
}
