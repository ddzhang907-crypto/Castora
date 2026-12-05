package com.echo.xcast.realtime.sync

import com.echo.xcast.api.*
import org.junit.Assert.*
import org.junit.Test

class MirrorAvSyncTest {
    @Test fun queuedSamplesFollowAbsoluteClockInsteadOfWaitingAgainPerFrame() {
        val clock = MirrorAvSync().apply { configure(true); setMode(MirrorPlaybackMode.SYNCHRONIZED, 1) }
        clock.audio(1_000_000, 100_000, 1_000_000, true, 0)
        clock.video(1_000_000, 1_000_000, 0)
        assertEquals(85_000L, clock.videoWaitUs(1_000_000, 1_000_000))
        assertEquals(0L, clock.videoWaitUs(1_000_000, 1_085_000))
        assertEquals(33_000L, clock.videoWaitUs(1_033_000, 1_085_000))
        clock.clear()
        clock.audio(1_100_000, 0, 1_000_000, true, 0)
        clock.video(1_000_000, 1_000_000, 0)
        assertEquals(85_000L, clock.audioWaitUs(1_100_000, 0, 1_000_000))
        assertEquals(5_000L, clock.audioWaitUs(1_120_000, 15_000, 1_085_000))
    }
    @Test fun defaultAndFastNeverWaitAndRejectStaleRevision() {
        val clock = MirrorAvSync().apply { configure(true) }
        clock.audio(1_000_000, 20_000, 1_000_000, true, 0)
        clock.video(1_300_000, 1_000_000, 0)
        assertEquals(0L, clock.videoDelayUs(1_000_000))
        clock.setMode(MirrorPlaybackMode.SYNCHRONIZED, 1)
        clock.setMode(MirrorPlaybackMode.FAST, 2)
        clock.setMode(MirrorPlaybackMode.SYNCHRONIZED, 1)
        assertEquals(MirrorPlaybackMode.FAST, clock.snapshot(1_000_000).requested)
        assertEquals(2L, clock.snapshot(1_000_000).revision)
    }
    @Test fun eitherTrackCanWaitButCorrectionIsCapped() {
        val clock = MirrorAvSync().apply { configure(true); setMode(MirrorPlaybackMode.SYNCHRONIZED, 1) }
        clock.audio(1_000_000, 20_000, 1_000_000, true, 0)
        clock.video(1_300_000, 1_000_000, 0)
        assertEquals(200_000L, clock.videoDelayUs(1_000_000))
        assertEquals(0L, clock.audioDelayUs(1_000_000))
        assertEquals(MirrorSyncStatus.LIMITED, clock.snapshot(1_000_000).status)
        clock.clear()
        clock.audio(1_120_000, 20_000, 1_000_000, true, 0)
        clock.video(1_000_000, 1_000_000, 0)
        assertEquals(85_000L, clock.audioDelayUs(1_000_000))
        assertEquals(0L, clock.videoDelayUs(1_000_000))
    }
    @Test fun invalidMissingOrStaleClockDoesNotInventSynchronization() {
        val clock = MirrorAvSync().apply { configure(true); setMode(MirrorPlaybackMode.SYNCHRONIZED, 1) }
        clock.video(1_000_000, 1_000_000, 0)
        clock.audio(1_100_000, 20_000, 1_000_000, false, 0)
        assertEquals(0L, clock.audioDelayUs(1_000_000))
        assertEquals(MirrorSyncStatus.WAITING_FOR_CLOCK, clock.snapshot(1_000_000).status)
        clock.audio(1_020_000, 20_000, 1_000_000, true, 0)
        assertEquals(MirrorSyncStatus.APPLYING, clock.snapshot(1_000_000).status)
        clock.presented(1_000_000, 1_000_000)
        assertEquals(MirrorSyncStatus.SYNCHRONIZED, clock.snapshot(1_000_000).status)
        assertEquals(0L, clock.audioDelayUs(1_500_001))
        assertEquals(MirrorSyncStatus.WAITING_FOR_CLOCK, clock.snapshot(1_500_001).status)
        clock.configure(false)
        assertEquals(MirrorSyncStatus.UNAVAILABLE, clock.snapshot(1_500_001).status)
    }
    @Test fun discontinuityClearsBothAnchorsWithoutResettingChoice() {
        val clock = MirrorAvSync().apply { configure(true); setMode(MirrorPlaybackMode.SYNCHRONIZED, 4) }
        clock.audio(1_020_000, 20_000, 1_000_000, true, 0)
        clock.video(1_000_000, 1_000_000, 0)
        clock.video(5_000_000, 1_020_000, 0)
        assertEquals(MirrorSyncStatus.WAITING_FOR_CLOCK, clock.snapshot(1_020_000).status)
        assertEquals(4L, clock.snapshot(1_020_000).revision)
        assertEquals(0L, clock.videoDelayUs(1_020_000))
    }
}
