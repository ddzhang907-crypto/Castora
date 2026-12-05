package com.echo.xcast.realtime.diagnostics

import com.echo.xcast.realtime.container.ExtractedSamples

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class VideoStartupDiagnosticsTest {
    @Test fun repeatedTransportLossReportsPrefixRetentionWithoutClaimingIdrDestruction() {
        val logs = mutableListOf<String>()
        var requests = 0
        val source = ExtractedSamples({ requests++ }, { 1000 }, diagnostic = logs::add)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        source.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        video.offer(byteArrayOf(1), 0, true, 1)
        source.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        repeat(100) { source.discontinuity(ContainerDiscontinuity.PACKET_LOSS) }
        assertEquals(2, requests)
        val resets = logs.filter { "reason=PACKET_LOSS" in it }
        assertEquals(1, resets.size)
        assertTrue(resets.last().contains("action=preserve_prefix"))
        val lease = source.open(1); val buffer = ByteBuffer.allocate(16)
        lease.read(buffer, 0)
        assertTrue((lease.read(buffer, 0) as SampleReadResult.Sample).info.keyFrame)
        source.close()
    }

    @Test fun coldDecoderExpiryIdentifiesTheQueuedIdrWithoutChangingRecovery() {
        var now = 95_000L
        val logs = mutableListOf<String>()
        val recovery = mutableListOf<Boolean>()
        val source = ExtractedSamples({}, { now }, recovery::add, logs::add)
        val track = source.track(1)
        track.format(MediaTrack("video/avc", 90000))
        val lease = source.open(1) as VideoDiagnosticLease
        val buffer = ByteBuffer.allocate(16)
        val epoch = (lease.read(buffer, 0) as SampleReadResult.FormatChanged).streamEpoch
        lease.videoDiagnostics!!.codec("CREATING")
        track.offer(byteArrayOf(1), 100, true, 0)
        now = 3_000_001
        track.offer(byteArrayOf(2), 200, false, now)
        val cleared = logs.single { "reason=READ_AGE" in it }
        assertTrue(cleared, "queuedIdrs=[1]" in cleared && "oldestAgeUs=3000001" in cleared)
        assertTrue(cleared, "codec=CREATING" in cleared && "action=reset" in cleared)
        assertEquals(epoch + 1, (lease.read(buffer, 0) as SampleReadResult.FormatChanged).streamEpoch)
        assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
        assertEquals(listOf(true), recovery)
        track.offer(byteArrayOf(3), 300, true, now)
        val fresh = (lease.read(buffer, 0) as SampleReadResult.Sample).info
        lease.videoDiagnostics!!.idr("submitted", fresh, 2)
        assertEquals(listOf(true, false), recovery)
        assertFalse(logs.any { "event=idr_" in it })
        lease.videoDiagnostics!!.decoded(300)
        assertTrue(logs.any { "event=first_decoded" in it && "lastSubmittedIdr=2" in it })
        source.close()
    }

    @Test fun readExpiryAndTransportLossHaveDifferentCausesAndCoalesceRepeatedRecovery() {
        var now = 1L
        val logs = mutableListOf<String>()
        var requests = 0
        val source = ExtractedSamples({ requests++ }, { now }, diagnostic = logs::add)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        val lease = source.open(1); val buffer = ByteBuffer.allocate(16)
        lease.read(buffer, 0)
        video.offer(byteArrayOf(1), 0, true, now)
        now += 3_000_001
        assertTrue(lease.read(buffer, 0) is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
        repeat(100) { source.discontinuity(ContainerDiscontinuity.PACKET_LOSS) }
        assertEquals(1, requests)
        assertEquals(1, logs.count { "reason=READ_AGE" in it && "action=reset" in it && "queuedIdrs=[1]" in it })
        assertEquals(1, logs.count { "reason=PACKET_LOSS" in it && "action=preserve_prefix" in it })
        now += 30_000_000
        source.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        assertTrue(logs.last().contains("PACKET_LOSS=101"))
        source.close()
    }

    @Test fun idrEvidenceIsSummarizedAtFirstOutputWithoutPerStageLogs() {
        val logs = mutableListOf<String>()
        val source = ExtractedSamples({}, { 1000 }, diagnostic = logs::add)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        val audio = source.track(2); audio.format(MediaTrack("audio/raw", 48000))
        val lease = source.open(1) as VideoDiagnosticLease
        assertNull((source.open(2) as VideoDiagnosticLease).videoDiagnostics)
        val trace = lease.videoDiagnostics!!
        repeat(20) { trace.codec("CREATING") }
        assertFalse(logs.any { "event=codec" in it })
        val buffer = ByteBuffer.allocate(16)
        lease.read(buffer, 0)
        repeat(12) {
            video.offer(byteArrayOf(1), it.toLong(), true, 1)
            val info = (lease.read(buffer, 0) as SampleReadResult.Sample).info
            trace.idr("submitted", info, 1)
        }
        assertEquals(0, logs.count { "event=idr_queued" in it })
        assertEquals(0, logs.count { "event=idr_dequeued" in it })
        assertEquals(0, logs.count { "event=idr_submitted" in it })
        repeat(20) { trace.decoded(3) }
        assertEquals(1, logs.count { "event=first_decoded" in it })
        trace.output("TEXTURE", 100)
        assertTrue(logs.last().contains("lastSubmittedIdr=12"))
        val count = logs.size
        video.offer(byteArrayOf(2), 12, true, 1)
        trace.idr("submitted", (lease.read(buffer, 0) as SampleReadResult.Sample).info, 1)
        trace.codec("RELEASING"); trace.output("CODEC", 101)
        assertEquals(count, logs.size)
        source.close()
    }
}
