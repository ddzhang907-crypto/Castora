package com.echo.xcast.receiver.stream

import com.echo.xcast.receiver.control.PreparedMedia
import com.echo.xcast.wire.AudioConfig
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.Rtcp
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.VideoConfig
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.VideoRtp

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.common.android.LanEndpoint
import com.echo.xcast.wire.*
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class XCastMediaBackendTest {
    @Test fun readyWaitsForConsumerAndUdpRejectsWrongPeerAndSsrc() = scenario(false)
    @Test fun optedInUdpProducesCompoundReportsAndBoundedNack() = scenario(true)
    @Test fun interfaceOnlyEndpointSupportsMediaAndFeedbackWithoutNetworkHandle() = scenario(true, null)
    @Test fun downgradedVideoKeepsTheSameUdpEndpointSessionAndUnchangedAudio() = scenario(true, trackUpdate = true)
    private fun scenario(adaptive: Boolean, networkId: Long? = 1, trackUpdate: Boolean = false) = runBlocking {
        val registry = XCastSamples()
        val submitted = CompletableDeferred<MediaInput.SampleStream>()
        val commands = java.util.concurrent.CopyOnWriteArrayList<CastCommand>()
        var lease: SampleStreamLease? = null
        var audioLease: SampleStreamLease? = null
        val sink = CommandSink { command ->
            commands += command
            if (command is CastCommand.SetMedia) submitted.complete(command.media.input as MediaInput.SampleStream)
            if (command == CastCommand.EndSession) { lease?.close(); audioLease?.close() }
            CommandResult.Accepted
        }
        val sender = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val stranger = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val config = MediaConfig(1, sender.localPort, VideoConfig(if (trackUpdate) 1920 else 1280,
            if (trackUpdate) 1080 else 720, 30, 3_000_000, 7, 0, "Z0IAH/QCgC3I", "aM48gA=="),
            AudioConfig(9, 0, "EZA="), adaptive, performanceTiers = trackUpdate,
            realtimeV2 = trackUpdate, trackUpdates = trackUpdate)
        val endpoint = LanEndpoint("lo", "127.0.0.1", networkId, false)
        val backend = XCastMediaBackend(this, endpoint, "test", sink, registry,
            { route, _ -> assertEquals(endpoint, route) }, { fail("Unexpected disconnect") }, { _, _ -> }, LogSink.NONE)
        val preparation = async(Dispatchers.IO) { backend.prepare(config, InetSocketAddress("127.0.0.1", sender.localPort)) }
        var ready: PreparedMedia? = null
        try {
            val input = withTimeout(2000) { submitted.await() }
            assertTrue(commands.first() is CastCommand.BeginStartup)
            assertFalse(preparation.isCompleted)
            lease = registry.open(input.resource, 1)
            if (!trackUpdate) assertFalse(preparation.isCompleted)
            audioLease = registry.open(input.resource, 2)
            ready = withTimeout(2000) { preparation.await() }
            ready.start()
            val destination = InetSocketAddress("127.0.0.1", ready.udpPort)
            val buffer = ByteBuffer.allocate(64)
            assertTrue(lease.read(buffer, 0) is SampleReadResult.FormatChanged)
            val valid = VideoRtp(0, 90_000, 7, true, byteArrayOf(0x65, 1)).bytes()
            val wrongSsrc = VideoRtp(0, 90_000, 8, true, byteArrayOf(0x65, 1)).bytes()
            stranger.send(DatagramPacket(valid, valid.size, destination))
            sender.send(DatagramPacket(wrongSsrc, wrongSsrc.size, destination))
            assertEquals(SampleReadResult.Timeout, withContext(Dispatchers.IO) { lease.read(buffer, 60) })
            sender.send(DatagramPacket(valid, valid.size, destination))
            val sample = withContext(Dispatchers.IO) { lease.read(buffer, 300) } as SampleReadResult.Sample
            assertTrue(sample.info.keyFrame); assertEquals(6, sample.info.size)
            assertTrue(audioLease.read(buffer, 0) is SampleReadResult.FormatChanged)
            val wrongAudio = AudioRtp(65535, 48_000, 10, byteArrayOf(0x21, 0x10)).bytes()
            sender.send(DatagramPacket(wrongAudio, wrongAudio.size, destination))
            assertEquals(SampleReadResult.Timeout, withContext(Dispatchers.IO) { audioLease.read(buffer, 30) })
            val audio = AudioRtp(65535, 48_000, 9, byteArrayOf(0x21, 0x10)).bytes()
            sender.send(DatagramPacket(audio, audio.size, destination))
            val sound = withContext(Dispatchers.IO) { audioLease.read(buffer, 200) } as SampleReadResult.Sample
            assertEquals(2, sound.info.trackId); assertEquals(1_000_000, sound.info.presentationTimeUs)
            if (adaptive) {
                lease.reportPlayback(SamplePlaybackFeedback(sample.info.streamEpoch, 1, true,
                    SamplePlaybackStatistics(System.nanoTime() / 1000, 1, 1, 0)))
                var nextSequence = 2
                val gaps = mutableSetOf<Int>()
                fun sendGap() {
                    gaps += nextSequence - 1
                    val gap = VideoRtp(nextSequence, 90_000L + 3000L * nextSequence, 7, true, byteArrayOf(0x65, 2)).bytes()
                    sender.send(DatagramPacket(gap, gap.size, destination))
                    nextSequence += 2
                }
                sendGap()
                sender.soTimeout = 1000
                var app = false; var nack = false
                withContext(Dispatchers.IO) {
                    val received = ByteArray(1200)
                    val packet = DatagramPacket(received, received.size)
                    repeat(24) { attempt ->
                        if (!nack && attempt > 0 && attempt % 3 == 0) sendGap()
                        if (!app || !nack) {
                            packet.length = received.size; sender.receive(packet)
                            val feedback = requireNotNull(Rtcp.parse(received, packet.length))
                            assertTrue(feedback.all { it.ssrc == ready.feedbackSsrc })
                            app = app || feedback.filterIsInstance<RtcpPacket.App>().any { it.stats.generation == 1L }
                            nack = nack || feedback.filterIsInstance<RtcpPacket.Nack>().any { it.mediaSsrc == 7L && it.sequences.size == 1 && it.sequences.single() in gaps }
                        }
                    }
                }
                assertTrue("Missing compound application feedback", app); assertTrue("Missing NACK for an induced sequence gap", nack)
            }
            if (trackUpdate) {
                val downgraded = config.copy(generation = 2, video = config.video.copy(width = 1280,
                    height = 720, bitrate = 1_500_000, ssrc = 11))
                ready.update(downgraded)
                val changed = lease.read(buffer, 0) as SampleReadResult.FormatChanged
                assertEquals(1280, changed.track.width)
                assertEquals(720, changed.track.height)
                assertEquals(2L, changed.track.formatGeneration)
                val active = ready
                assertThrows(IllegalArgumentException::class.java) { active.update(config) }
                val oldVideo = VideoRtp(30, 180_000, 7, true, byteArrayOf(0x65, 3)).bytes()
                val newVideo = VideoRtp(0, 180_000, 11, true, byteArrayOf(0x65, 4)).bytes()
                val nextAudio = AudioRtp(0, 49_024, 9, byteArrayOf(0x21, 0x11)).bytes()
                for (packet in listOf(oldVideo, newVideo, nextAudio))
                    sender.send(DatagramPacket(packet, packet.size, destination))
                val frame = withContext(Dispatchers.IO) { lease.read(buffer, 500) } as SampleReadResult.Sample
                assertEquals(2L, frame.info.formatGeneration)
                assertEquals(4.toByte(), buffer.get(buffer.limit() - 1))
                val continued = withContext(Dispatchers.IO) { audioLease.read(buffer, 500) } as SampleReadResult.Sample
                assertEquals(sound.info.formatGeneration, continued.info.formatGeneration)
                assertTrue(continued.info.presentationTimeUs > sound.info.presentationTimeUs)
                assertFalse(continued.info.discontinuity)
                assertEquals(1, commands.count { it is CastCommand.SetMedia })
            }
            ready.retire()
            assertTrue(commands.last() == CastCommand.EndSession)
            assertEquals(SampleReadResult.Closed, lease.read(buffer, 0))
            assertTrue(runCatching { registry.open(input.resource, 1) }.isFailure)
            ready = null
        } finally {
            ready?.retire(); preparation.cancelAndJoin(); lease?.close(); audioLease?.close(); sender.close(); stranger.close()
        }
    }
}
