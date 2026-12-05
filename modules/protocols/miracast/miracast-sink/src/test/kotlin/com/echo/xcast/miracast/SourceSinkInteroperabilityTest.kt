package com.echo.xcast.miracast

import com.echo.xcast.miracast.rtsp.RtspFramer
import com.echo.xcast.miracast.rtsp.WfdNegotiation
import com.echo.xcast.miracast.source.AudioMode
import com.echo.xcast.miracast.source.MediaSource
import com.echo.xcast.miracast.source.SourceConfig
import com.echo.xcast.miracast.source.VideoMode
import com.echo.xcast.miracast.source.WfdSourceSession
import org.junit.Assert.*
import org.junit.Test

/** Existing sink and independent source communicate only through encoded RTSP bytes. */
class SourceSinkInteroperabilityTest {
    @Test fun aacLpcmSilentAndFullHdHandshakesMatchCurrentReceiver() {
        for (audio in AudioMode.entries) for (mode in listOf(VideoMode.HD30, VideoMode.FHD60)) {
            val source = WfdSourceSession("192.168.20.2", "interop", SourceConfig(source = MediaSource.PATTERN, video = mode, audio = audio), 5000 to 5001)
            val sink = WfdNegotiation("192.168.20.2", 4000, 4001)
            val toSource = com.echo.xcast.miracast.source.RtspFramer()
            val toSink = RtspFramer()
            val queue = ArrayDeque<Pair<Boolean, ByteArray>>()
            var playing = false
            var idr = 0
            var closed = false
            fun sourceEffects(effects: List<WfdSourceSession.Effect>) {
                effects.forEach { effect -> when (effect) {
                    is WfdSourceSession.Effect.Send -> queue.addLast(false to effect.message.encode())
                    WfdSourceSession.Effect.Prepare -> sourceEffects(source.prepared(10))
                    WfdSourceSession.Effect.Play -> playing = true
                    WfdSourceSession.Effect.RequestIdr -> idr++
                    is WfdSourceSession.Effect.Close -> closed = true
                    else -> Unit
                } }
            }
            fun sinkEffects(effects: List<WfdNegotiation.Effect>) {
                effects.forEach { effect -> when (effect) {
                    is WfdNegotiation.Effect.Send -> queue.addLast(true to effect.message.encode())
                    WfdNegotiation.Effect.ReserveMedia -> sinkEffects(sink.mediaReserved())
                    is WfdNegotiation.Effect.Transport -> { assertEquals(5000, effect.rtpPort); assertEquals(5001, effect.rtcpPort) }
                    else -> Unit
                } }
            }
            fun drain() {
                var iterations = 0
                while (queue.isNotEmpty()) {
                    check(++iterations <= 100)
                    val (isSource, bytes) = queue.removeFirst()
                    if (isSource) toSource.feed(bytes).forEach { sourceEffects(source.receive(it, 10)) }
                    else toSink.feed(bytes).forEach { sinkEffects(sink.receive(it)) }
                }
            }
            sourceEffects(source.start(0)); drain()
            assertTrue(playing); assertEquals(WfdNegotiation.Phase.PLAYING, sink.phase)
            sourceEffects(source.tick(20010)); drain()
            sinkEffects(sink.recoverVideo(true, 20011)); drain(); assertEquals(1, idr)
            repeat(20) {
                sourceEffects(source.setPaused(true, 20011)); drain()
                assertEquals(WfdSourceSession.Phase.PAUSED, source.phase)
                assertEquals(WfdNegotiation.Phase.PAUSED, sink.phase)
                assertTrue(source.setPaused(true, 20011).isEmpty())
                sourceEffects(source.setPaused(false, 20011)); drain()
                assertEquals(WfdSourceSession.Phase.PLAYING, source.phase)
                assertEquals(WfdNegotiation.Phase.PLAYING, sink.phase)
                sinkEffects(sink.setPaused(true)); drain()
                assertEquals(WfdSourceSession.Phase.PAUSED, source.phase)
                sinkEffects(sink.setPaused(false)); drain()
                assertEquals(WfdSourceSession.Phase.PLAYING, source.phase)
            }
            sourceEffects(source.stop(20012)); drain()
            assertTrue(closed); assertEquals(WfdNegotiation.Phase.CLOSED, sink.phase)
        }
    }
}
