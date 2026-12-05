package com.echo.xcast.realtime.container

import com.echo.xcast.api.*
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class ContainerSamplesTest {
    @Test fun initialIdrFeedbackDoesNotResetHealthyVideoOrAudioQueues() {
        val feedback = mutableListOf<Boolean>()
        val source = ExtractedSamples({}, { 1000 }, feedback::add, awaitInitialVideo = true)
        assertEquals(listOf(true), feedback)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        val audio = source.track(2); audio.format(MediaTrack("audio/raw", 48000, sampleRate = 48000, channels = 2))
        val vl = source.open(1); val al = source.open(2); val buffer = ByteBuffer.allocate(32)
        val ve = (vl.read(buffer, 0) as SampleReadResult.FormatChanged).streamEpoch
        val ae = (al.read(buffer, 0) as SampleReadResult.FormatChanged).streamEpoch
        audio.offer(byteArrayOf(1), 0, true, 10)
        video.offer(byteArrayOf(2), 1, true, 20)
        assertEquals(listOf(true, false), feedback)
        assertEquals(ve, (vl.read(buffer, 0) as SampleReadResult.Sample).info.streamEpoch)
        assertEquals(ae, (al.read(buffer, 0) as SampleReadResult.Sample).info.streamEpoch)
        video.offer(byteArrayOf(3), 2, false, 30)
        assertEquals(ve, (vl.read(buffer, 0) as SampleReadResult.Sample).info.streamEpoch)
        assertEquals(listOf(true, false), feedback); source.close()
    }
    @Test fun lossBeforeVideoFormatKeepsRecoveryIntentUntilFirstIdr() {
        val feedback = mutableListOf<Boolean>()
        val source = ExtractedSamples({}, { 1000 }, feedback::add)
        repeat(3) { source.discontinuity(ContainerDiscontinuity.BUFFER_DISCARD) }
        assertEquals(listOf(true), feedback)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        video.offer(byteArrayOf(1), 0, false, 1)
        assertEquals(listOf(true), feedback)
        video.offer(byteArrayOf(2), 1, true, 2)
        assertEquals(listOf(true, false), feedback)
        source.close()
    }
    @Test fun softAudioLossPreservesQueuedSamplesAndDecoderEpoch() {
        var requests = 0
        val source = ExtractedSamples({ requests++ }, { 1000 })
        val track = source.track(1); track.format(MediaTrack("audio/mp4a-latm", 48000, sampleRate = 48000, channels = 2))
        val lease = source.open(1); val buffer = ByteBuffer.allocate(32)
        lease.read(buffer, 0)
        track.offer(byteArrayOf(1), 0, true, 10)
        track.discontinuity(soft = true)
        track.offer(byteArrayOf(2), 1, true, 20)
        val before = lease.read(buffer, 0) as SampleReadResult.Sample
        val after = lease.read(buffer, 0) as SampleReadResult.Sample
        assertFalse(before.info.discontinuity); assertTrue(after.info.discontinuity)
        assertEquals(before.info.streamEpoch, after.info.streamEpoch); assertEquals(0, requests)
        source.close()
    }
    @Test fun repeatedVideoDamageFlushesOnceAndAudioContinuesUntilIdr() {
        val feedback = mutableListOf<Boolean>()
        val source = ExtractedSamples({}, { 1000 }, feedback::add)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        val audio = source.track(2); audio.format(MediaTrack("audio/raw", 48000, sampleRate = 48000, channels = 2))
        val vl = source.open(1); val al = source.open(2); val buffer = ByteBuffer.allocate(32)
        vl.read(buffer, 0); al.read(buffer, 0)
        video.offer(byteArrayOf(1), 0, true, 10); vl.read(buffer, 0)
        source.discontinuity(ContainerDiscontinuity.PACKET_LOSS)
        assertTrue(vl.read(buffer, 0) is SampleReadResult.FormatChanged)
        repeat(5) { source.discontinuity(ContainerDiscontinuity.PACKET_LOSS); video.offer(byteArrayOf(2), 1, false, 20) }
        assertEquals(SampleReadResult.Timeout, vl.read(buffer, 0))
        audio.offer(byteArrayOf(3), 2, true, 30)
        assertTrue(al.read(buffer, 0) is SampleReadResult.Sample)
        assertEquals(listOf(true), feedback)
        video.offer(byteArrayOf(4), 3, true, 40)
        assertTrue((vl.read(buffer, 0) as SampleReadResult.Sample).info.keyFrame)
        assertEquals(listOf(true, false), feedback)
        source.close()
    }
    @Test fun repeatedContainerDiscardsPreserveCompleteAudioAndCoalesceVideoRecovery() {
        val feedback = mutableListOf<Boolean>()
        val source = ExtractedSamples({}, { 1000 }, feedback::add)
        val video = source.track(1); video.format(MediaTrack("video/avc", 90000))
        val audio = source.track(2); audio.format(MediaTrack("audio/mp4a-latm", 48000, sampleRate = 48000, channels = 2))
        val vl = source.open(1); val al = source.open(2); val buffer = ByteBuffer.allocate(32)
        val beforeVideo = vl.read(buffer, 0) as SampleReadResult.FormatChanged
        val beforeAudio = al.read(buffer, 0) as SampleReadResult.FormatChanged
        video.offer(byteArrayOf(1), 100, true, 10)
        audio.offer(byteArrayOf(2), 200, true, 20)
        repeat(40) {
            source.discontinuity(ContainerDiscontinuity.BUFFER_DISCARD)
            video.offer(byteArrayOf(3), 300, false, 30)
        }
        audio.offer(byteArrayOf(4), 400, true, 40)
        val first = al.read(buffer, 0) as SampleReadResult.Sample
        assertEquals(2, buffer.get().toInt()); assertFalse(first.info.discontinuity)
        assertEquals(200L, first.info.presentationTimeUs); assertEquals(20L, first.info.receivedTimeUs)
        val second = al.read(buffer, 0) as SampleReadResult.Sample
        assertEquals(4, buffer.get().toInt()); assertTrue(second.info.discontinuity)
        assertEquals(400L, second.info.presentationTimeUs); assertEquals(40L, second.info.receivedTimeUs)
        assertEquals(beforeAudio.streamEpoch, first.info.streamEpoch)
        assertEquals(beforeAudio.streamEpoch, second.info.streamEpoch)
        val intact = vl.read(buffer, 0) as SampleReadResult.Sample
        assertTrue(intact.info.keyFrame); assertEquals(beforeVideo.streamEpoch, intact.info.streamEpoch)
        val afterVideo = vl.read(buffer, 0) as SampleReadResult.FormatChanged
        assertEquals(beforeVideo.streamEpoch + 1, afterVideo.streamEpoch)
        assertEquals(SampleReadResult.Timeout, vl.read(buffer, 0)); assertEquals(listOf(true), feedback)
        video.offer(byteArrayOf(5), 500, true, 50)
        assertTrue((vl.read(buffer, 0) as SampleReadResult.Sample).info.keyFrame)
        assertEquals(listOf(true, false), feedback)
        source.close()
    }
    @Test fun sourceAndLegacyBoundariesStillClearAudioAfterSoftContainerLoss() {
        for (reason in listOf(ContainerDiscontinuity.SOURCE_RESET, null)) {
            val source = ExtractedSamples({}, { 1000 })
            val audio = source.track(1); audio.format(MediaTrack("audio/mp4a-latm", 48000, sampleRate = 48000, channels = 2))
            val lease = source.open(1); val buffer = ByteBuffer.allocate(32)
            val before = lease.read(buffer, 0) as SampleReadResult.FormatChanged
            audio.offer(byteArrayOf(1), 100, true, 10)
            source.discontinuity(ContainerDiscontinuity.BUFFER_DISCARD)
            audio.offer(byteArrayOf(2), 200, true, 20)
            source.discontinuity(reason)
            val after = lease.read(buffer, 0) as SampleReadResult.FormatChanged
            assertEquals(before.streamEpoch + 1, after.streamEpoch)
            assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
            audio.offer(byteArrayOf(3), 300, true, 30)
            val fresh = lease.read(buffer, 0) as SampleReadResult.Sample
            assertEquals(3, buffer.get().toInt()); assertFalse(fresh.info.discontinuity)
            assertEquals(after.streamEpoch, fresh.info.streamEpoch)
            source.close()
        }
    }
    @Test fun truncatedLpcmCanBeDroppedButUnsupportedFormatStillFails() {
        val packet = ByteArray(324).apply { this[0] = 0xa0.toByte(); this[1] = 1; this[3] = 0x11 }
        assertTrue(WfdLpcm.isTruncated(packet, 3)); assertTrue(WfdLpcm.isTruncated(packet, 323))
        assertFalse(WfdLpcm.isTruncated(packet, 324))
        packet[3] = 0x51
        assertThrows(IllegalArgumentException::class.java) { WfdLpcm.isTruncated(packet, 323) }
    }
    @Test fun lpcmConvertsBigEndianAndRejectsIncompleteStereoPacket() {
        val packet = ByteArray(324)
        packet[0] = 0xa0.toByte(); packet[1] = 1; packet[3] = 0x11
        packet[4] = 0x12; packet[5] = 0x34; packet[6] = 0x56; packet[7] = 0x78
        val decoded = WfdLpcm.decode(packet)
        assertEquals(48000, decoded.sampleRate)
        assertArrayEquals(byteArrayOf(0x34, 0x12, 0x78, 0x56), decoded.pcm.take(4).toByteArray())
        packet[3] = 0x09
        assertEquals(44100, WfdLpcm.decode(packet).sampleRate)
        assertThrows(IllegalArgumentException::class.java) { WfdLpcm.decode(packet, 323) }
        packet[3] = 0x51
        assertThrows(IllegalArgumentException::class.java) { WfdLpcm.decode(packet) }
    }
    @Test fun sampleOverflowRequiresNewIdrAndAnnouncesEpochBeforeSamples() {
        var now = 1L; var requested = 0
        val source = ExtractedSamples({ requested++ }, { now })
        val track = source.track(10)
        track.format(MediaTrack("video/avc", 90000, width = 1920, height = 1080,
            codecSpecificData = listOf(CodecConfig(byteArrayOf(1)), CodecConfig(byteArrayOf(2)))))
        val lease = source.open(10); val buffer = ByteBuffer.allocateDirect(128)
        val first = lease.read(buffer) as SampleReadResult.FormatChanged
        track.offer(byteArrayOf(1), 1, true, now)
        assertTrue(lease.read(buffer) is SampleReadResult.Sample)
        repeat(193) { track.offer(byteArrayOf(2), 2, false, now) }
        assertEquals(1, requested)
        val second = lease.read(buffer) as SampleReadResult.FormatChanged
        assertTrue(second.streamEpoch > first.streamEpoch)
        assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
        track.offer(byteArrayOf(3), 3, true, now)
        assertTrue((lease.read(buffer) as SampleReadResult.Sample).info.keyFrame)
        track.offer(byteArrayOf(4), 4, false, now); now = 1_500_002
        assertTrue(lease.read(buffer, 0) is SampleReadResult.FormatChanged)
        assertEquals(SampleReadResult.Timeout, lease.read(buffer, 0))
        source.close(); assertEquals(SampleReadResult.Closed, lease.read(buffer, 0))
    }
}
