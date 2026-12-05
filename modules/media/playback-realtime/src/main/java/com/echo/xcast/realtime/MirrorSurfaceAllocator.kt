package com.echo.xcast.realtime

/** Shared by all mirror backends. A session keeps its surface until its video worker retires. */
class MirrorSurfaceAllocator {
    private var primary: Lease? = null

    @Synchronized internal fun acquire(requested: RealtimeOptions.VideoSurface, surfaceSupported: Boolean = true): Lease {
        val surface = if (!surfaceSupported) RealtimeOptions.VideoSurface.TEXTURE else when (requested) {
            RealtimeOptions.VideoSurface.AUTO -> if (primary == null)
                RealtimeOptions.VideoSurface.SURFACE else RealtimeOptions.VideoSurface.TEXTURE
            else -> requested
        }
        return Lease(surface).also {
            if (surface == RealtimeOptions.VideoSurface.SURFACE && primary == null) primary = it
        }
    }

    internal inner class Lease(val surface: RealtimeOptions.VideoSurface) : AutoCloseable {
        override fun close() = synchronized(this@MirrorSurfaceAllocator) {
            if (primary === this) primary = null
        }
    }
}
