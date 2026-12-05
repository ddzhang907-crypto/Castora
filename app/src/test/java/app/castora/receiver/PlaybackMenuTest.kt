package app.castora.receiver

import app.castora.core.*
import org.junit.Assert.*
import org.junit.Test

class PlaybackMenuTest {
    @Test
    fun onlyDismissingTheWholeMenuRestoresTheChevron() {
        val menu = PlayerMenu()
        assertEquals(MenuLayer.Hidden, menu.layer)
        menu.interact()
        assertEquals(MenuLayer.Progress, menu.layer)
        menu.expand()
        menu.dim()
        assertEquals(MenuLayer.Expanded, menu.layer)
        assertTrue(menu.dimmed)
        menu.interact()
        assertEquals(MenuLayer.Expanded, menu.layer)
        assertFalse(menu.dimmed)
        menu.hide()
        assertEquals(MenuLayer.Hidden, menu.layer)
        menu.interact()
        assertEquals(MenuLayer.Progress, menu.layer)
    }

    @Test
    fun shortSeekAndHeldPreviewAreBoundedAndAccelerate() {
        val hold = SeekHold(1000, 10000, 1)
        assertEquals(15000L, hold.position(1100, 200000))
        assertEquals(8, hold.rate(2100))
        assertEquals(24, hold.rate(2250))
        assertEquals(64, hold.rate(3450))
        assertEquals(22120L, hold.position(2250, 200000))
        assertEquals(50920L, hold.position(3450, 200000))
        assertEquals(18000L, hold.position(6000, 18000))
        assertEquals(0L, SeekHold(1000, 3000, -1).position(1100, 200000))
        assertEquals("1:02:03", clockText(3723000))
    }

    @Test
    fun legacyConsentAndPartialListenerFailureRemainDistinctFromFullReadiness() {
        val both = CastProtocol.entries.toSet()
        val partial =
            mapOf(
                CastProtocol.Dlna to ListenerState.Listening,
                CastProtocol.AirPlay to ListenerState.Failed,
            )
        fun status(
            selected: Set<CastProtocol>,
            lan: Boolean = true,
            permission: Boolean = true,
            states: Map<CastProtocol, ListenerState> = partial,
        ) = homeStatus(selected, permission, lan, Reception.Ready, states)
        assertEquals(HomeStatus.Off, status(emptySet()))
        assertEquals(HomeStatus.Dlna, status(setOf(CastProtocol.Dlna)))
        assertEquals(HomeStatus.Dlna, status(both))
        assertEquals(HomeStatus.Network, status(both, lan = false))
        assertEquals(HomeStatus.Permission, status(both, permission = false))
        assertEquals(
            HomeStatus.Failed,
            status(both, states = both.associateWith { ListenerState.Failed }),
        )
        assertEquals(
            HomeStatus.Ready,
            status(both, states = both.associateWith { ListenerState.Listening }),
        )
    }
}
