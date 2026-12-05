package com.echo.xcast.realtime.session

import com.echo.xcast.realtime.container.ExtractedSamples

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class MirrorSampleRetentionTest {
    @Test fun intentionalHoldKeepsBothTracksAndOriginalTimestampsThenExpires() {
        for (video in listOf(false, true)) {
            var now = 1_000_000L
            val source = ExtractedSamples({}, { now })
            val queue = source.track(1).apply {
                format(MediaTrack(if (video) "video/avc" else "audio/mp4a-latm", 48000))
            }
            val lease = source.open(1)
            val buffer = ByteBuffer.allocate(16)
            lease.read(buffer, 0)
            lease.setOutputDelayBudgetUs(200_000)
            repeat(12) { index -> queue.offer(byteArrayOf(1), index.toLong(), index == 0, now) }
            now += 200_000
            repeat(12) {
                val sample = lease.read(buffer, 0) as SampleReadResult.Sample
                assertEquals(1_000_000L, sample.info.receivedTimeUs)
            }
            queue.offer(byteArrayOf(1), 13, false, now)
            now += if (video) 1_700_001 else 500_001
            assertFalse(lease.read(buffer, 0) is SampleReadResult.Sample)
            source.close()
        }
    }

    @Test fun disablingWaitAllowsBoundedDrainThenRestoresFastAdmission() {
        var now = 1_000_000L
        val source = ExtractedSamples({}, { now })
        val queue = source.track(1).apply { format(MediaTrack("audio/mp4a-latm", 48000)) }
        val lease = source.open(1)
        val buffer = ByteBuffer.allocate(16)
        lease.read(buffer, 0)
        lease.setOutputDelayBudgetUs(200_000)
        queue.offer(byteArrayOf(1), 0, true, now)
        now += 200_000
        lease.setOutputDelayBudgetUs(0)
        assertTrue(lease.read(buffer, 0) is SampleReadResult.Sample)
        now += 200_001
        lease.setOutputDelayBudgetUs(0) // Repeated FAST observations cannot extend grace.
        queue.offer(byteArrayOf(1), 1, true, now - 350_000)
        assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
        source.close()
    }
}
