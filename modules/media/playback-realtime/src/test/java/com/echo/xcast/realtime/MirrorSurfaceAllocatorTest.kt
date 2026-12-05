package com.echo.xcast.realtime

import com.echo.xcast.realtime.RealtimeOptions.VideoSurface.*
import org.junit.Assert.*
import org.junit.Test

class MirrorSurfaceAllocatorTest {
    @Test fun sharedBackendsReserveOneSurfaceAndKeepExistingSessionsStable() {
        val slots = MirrorSurfaceAllocator()
        val airplay = slots.acquire(AUTO)
        val miracast = slots.acquire(AUTO)
        val xcast = slots.acquire(AUTO)
        assertEquals(SURFACE, airplay.surface)
        assertEquals(TEXTURE, miracast.surface)
        assertEquals(TEXTURE, xcast.surface)
        miracast.close()
        assertEquals(TEXTURE, slots.acquire(AUTO).surface)
        airplay.close()
        assertEquals(TEXTURE, xcast.surface) // No live decoder/surface migration.
        val next = slots.acquire(AUTO)
        assertEquals(SURFACE, next.surface)
        airplay.close() // Late/double retirement cannot release the new owner.
        assertEquals(TEXTURE, slots.acquire(AUTO).surface)
        next.close()
    }

    @Test fun unsupportedHolderLifecycleAndExplicitTextureDoNotConsumePrimary() {
        val slots = MirrorSurfaceAllocator()
        assertEquals(TEXTURE, slots.acquire(AUTO, surfaceSupported = false).surface)
        assertEquals(TEXTURE, slots.acquire(TEXTURE).surface)
        assertEquals(SURFACE, slots.acquire(AUTO).surface)
    }
}
