package com.echo.xcast.miracast.wire

import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class RtspWireTraceTest {
    private fun request(seq: Int = 1, body: String = "") =
        RtspMessage("SET_PARAMETER * RTSP/1.0", mapOf("cseq" to "$seq"), body)

    private fun restore(lines: List<String>): ByteArray {
        val text = lines.joinToString("") { it.substringAfter(" data=") }
        val bytes = ByteArrayOutputStream()
        var index = 0
        while (index < text.length) {
            val value = text[index++]
            if (value != '\\') { bytes.write(value.code); continue }
            when (val escaped = text[index++]) {
                'r' -> bytes.write(13)
                'n' -> bytes.write(10)
                't' -> bytes.write(9)
                '\\' -> bytes.write(92)
                'x' -> { bytes.write(text.substring(index, index + 2).toInt(16)); index += 2 }
                else -> error("Unknown escape $escaped")
            }
        }
        return bytes.toByteArray()
    }

    @Test fun tcpFragmentsCoalescingAndUtf8PreserveExactCompleteMessages() {
        val logs = mutableListOf<String>()
        val trace = RtspWireTrace(RtspWireTrace.Role.SINK, logs::add, "connection")
        val body = "vendor: 中文\\\t\r\n"
        val raw = ("SET_PARAMETER * RTSP/1.0\r\ncSeQ :  2 \r\ncOnTeNt-LeNgTh: ${body.toByteArray().size}\r\n\r\n" + body).toByteArray()
        val framer = RtspFramer()
        val split = raw.size - 7
        assertTrue(framer.feed(raw.copyOfRange(0, split), onFrame = trace::received).isEmpty())
        assertTrue(logs.isEmpty())
        assertEquals(2, framer.feed(raw.copyOfRange(split, raw.size) + raw, onFrame = trace::received).size)
        for (event in 1..2) assertArrayEquals(raw, restore(logs.filter { "event=$event " in it }))
        assertTrue(logs.any { "data=cSeQ :  2 \\r\\n" in it })
        assertTrue(logs.all { it.length < 1500 && it.all { char -> char.code in 32..126 } })
    }

    @Test fun noSessionFrameOrByteQuotaTruncatesLongMessages() {
        val logs = mutableListOf<String>()
        val trace = RtspWireTrace(RtspWireTrace.Role.SOURCE, logs::add, "long-session")
        repeat(60) { index ->
            val message = request(index, "a".repeat(if (index == 59) RtspFramer.MAX_BODY else 2000))
            trace.sent(message, message.encode())
            val lines = logs.filter { "event=${index + 1} " in it }
            assertArrayEquals(message.encode(), restore(lines))
            assertEquals(lines.size, lines.last().substringAfter(" part=").substringBefore(' ').substringAfter('/').toInt())
        }
        assertTrue(logs.all { "truncated=false" in it && it.length < 1500 })
        assertFalse(logs.any { "suppressed=true" in it })
    }

    @Test fun sourceAndSinkLabelTheSameWireDirectionUnambiguously() {
        for (role in RtspWireTrace.Role.entries) {
            val logs = mutableListOf<String>()
            val trace = RtspWireTrace(role, logs::add, "roles")
            val request = request()
            trace.received(request, request.encode())
            trace.sent(RtspMessage.response(request), RtspMessage.response(request).encode())
            val peer = if (role == RtspWireTrace.Role.SOURCE) "SINK" else "SOURCE"
            assertTrue(logs.any { "dir=rx from=$peer to=$role kind=SET_PARAMETER cseq=1" in it })
            assertTrue(logs.any { "dir=tx from=$role to=$peer kind=200 cseq=1" in it })
        }
    }

    @Test fun concurrentSourceReadAndWriteKeepMessagePartsTogether() {
        val logs = mutableListOf<String>()
        val trace = RtspWireTrace(RtspWireTrace.Role.SOURCE, logs::add, "concurrent")
        val executor = Executors.newFixedThreadPool(2)
        try {
            val jobs = (0..1).map { direction -> executor.submit {
                repeat(30) { seq ->
                    val message = request(seq, "a".repeat(2500))
                    if (direction == 0) trace.received(message, message.encode()) else trace.sent(message, message.encode())
                }
            } }
            jobs.forEach { it.get(5, TimeUnit.SECONDS) }
            val events = logs.map { it.substringAfter(" event=").substringBefore(' ').toInt() }
            assertEquals((1..60).toList(), events.distinct())
            assertEquals(events.sorted(), events)
        } finally { executor.shutdownNow() }
    }
}
