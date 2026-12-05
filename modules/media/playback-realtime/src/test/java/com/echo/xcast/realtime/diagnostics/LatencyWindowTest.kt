package com.echo.xcast.realtime.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LatencyWindowTest {
    @Test fun retainedStaticPictureIsNotBacklogButGrowingUndecodedQueueIs() {
        val trace = VideoLatencyTrace()
        trace.submit(1, 100, 110)
        assertEquals(0L, trace.decodeQueueAgeUs(1_000_000))
        trace.submit(2, 200, 210)
        trace.submit(3, 300, 310)
        assertEquals(890L, trace.decodeQueueAgeUs(1000))
        trace.output(1, 1100)
        trace.output(1, 1101)
        assertEquals(1L, trace.decodedFrames)
        assertEquals(0L, trace.decodeQueueAgeUs(1200))
        trace.release(1, 1200, true)
        assertTrue(trace.rendered(1, 1250, 1300))
        assertFalse(trace.rendered(1, 1250, 1301))
        assertEquals(1L, trace.presentedFrames)
        trace.reset()
        assertEquals(0L, trace.decodedFrames)
        assertEquals(0L, trace.presentedFrames)
        assertEquals(0L, trace.decodeQueueAgeUs(2000))
        trace.submit(4, 1900, 2000)
        trace.output(4, 2010)
        trace.release(4, 2020, true)
        trace.rendered(4, 2030, 2100)
        assertTrue(trace.summary().contains("maxRenderCallbackGapUs=800"))
    }
    @Test fun boundedWindowAndUnknownSamples() {
        val window = LatencyWindow(4)
        assertEquals("unknown", window.summary())
        window.add(-1)
        (1L..8L).forEach(window::add)
        assertEquals("n=4,p50=6,p95=8,p99=8,max=8", window.summary())
    }
    @Test fun futurePtsIsOnlyAnIdentityAndResetRejectsOldCallbacks() {
        val trace = VideoLatencyTrace()
        trace.submit(999999999, 100, 110)
        trace.output(999999999, 125)
        trace.release(999999999, 130, true)
        assertTrue(trace.rendered(999999999, 145, 150))
        assertTrue(trace.summary().contains("receiverUs=[n=1,p50=45"))
        trace.submit(10, 200, 210); trace.release(10, 215, true); trace.reset()
        assertFalse(trace.rendered(10, 250, 255))
        assertTrue(trace.summary().contains("receiverUs=[n=1,"))
        trace.submit(11, 0, 300)
        assertTrue(trace.summary().contains("queueUs=[n=2,"))
    }
    @Test fun futureSurfaceTimestampCannotBecomeMeasuredDisplayLatency() {
        val trace = VideoLatencyTrace()
        trace.submit(60_000_100, 100, 110)
        trace.output(60_000_100, 115)
        trace.release(60_000_100, 120, true)
        trace.rendered(60_000_100, 60_000_100, 140)
        assertTrue(trace.summary().contains("surfaceUs=[unknown] receiverUs=[unknown]"))
        assertTrue(trace.summary().contains("receiverToCallbackUs=[n=1,p50=40"))
        assertTrue(trace.summary().contains("invalidRenderTimestamps=1"))
    }
    @Test fun keyFrameIdentityKeepsLocalStagesAndDoesNotSurviveResetOrDroppedOutput() {
        val trace = VideoLatencyTrace()
        trace.submit(50_000_000, 100, 130, keyFrame = true)
        trace.output(50_000_000, 140)
        trace.release(50_000_000, 150, true)
        trace.rendered(50_000_000, 160, 180)
        assertTrue(trace.summary().contains("lastKeyFrame=[ptsUs=50000000,queueUs=30,codecUs=10,releaseToCallbackUs=30,receiverToCallbackUs=80]"))
        trace.submit(50_020_000, 200, 230, keyFrame = true)
        trace.release(50_020_000, 240, false)
        assertFalse(trace.rendered(50_020_000, 250, 260))
        assertTrue(trace.summary().contains("lastKeyFrame=[ptsUs=50000000,"))
        trace.reset()
        assertTrue(trace.summary().contains("lastKeyFrame=[unknown]"))
    }
}
