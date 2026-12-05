package com.echo.xcast.wire

import com.echo.xcast.wire.adaptive.AdaptiveTransportPolicy
import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.transport.AudioRtp
import com.echo.xcast.wire.transport.RepairBudget
import com.echo.xcast.wire.transport.unwrapRtp

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** The same normative data is consumed by apps/sender-windows/tests/transport_test.cpp. */
class NativeConformanceTest {
    private val vectors = Json.parseToJsonElement(File(System.getProperty("xcast.repositoryRoot"), "tests/fixtures/xcast/transport.json").readText()).jsonObject
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun sharedWireBytesAndWraparound() {
        vectors.getValue("unwrap").jsonArray.forEach { item ->
            val r = item.jsonArray.map { it.jsonPrimitive.long }
            assertEquals(r[3], unwrapRtp(r[0], r[1], r[2].toInt()))
        }
        assertArrayEquals(hex(vectors.getValue("opusHeader").jsonPrimitive.content), OpusFormat.header())
        val payload = byteArrayOf(0xfc.toByte(), 1, 2)
        assertArrayEquals(hex(vectors.getValue("opusPacket").jsonPrimitive.content), AudioRtp(65535, 480, 9, payload, AudioCodec.OPUS).bytes())
        assertArrayEquals(hex(vectors.getValue("aacPacket").jsonPrimitive.content), AudioRtp(65535, 480, 9, payload, AudioCodec.AAC).bytes())
        val ccfb = RtcpPacket.Congestion(1, listOf(CongestionBlock(2, 65535, listOf(0x8200, 0, 0xa000))), 0x12345678)
        val packet = Rtcp.compound(RtcpPacket.Receiver(1, emptyList()), RtcpPacket.Cname(1, "x"), ccfb)
        assertArrayEquals(hex(vectors.getValue("ccfb").jsonPrimitive.content), packet)
        assertNotNull(Rtcp.parse(packet))
        assertNull(Rtcp.parse(packet.copyOf().also { it[it.size - 5] = 1 }))
    }

    @Test fun sharedTransportPolicyAndRepairCredit() {
        val policy = AdaptiveTransportPolicy()
        vectors.getValue("budget").jsonArray.forEach { item ->
            val r = item.jsonArray.map { it.jsonPrimitive }
            val actual = policy.select(TransportBudget.entries[r[0].int], r[1].long, r[2].long,
                r[3].long, r[4].long, r[5].boolean, r[6].boolean)
            assertEquals(r[7].int, actual.ordinal)
        }
        val repair = RepairBudget()
        vectors.getValue("repair").jsonArray.forEach { item ->
            val r = item.jsonArray.map { it.jsonPrimitive }
            if (r[0].int > 0) repair.source(r[0].int, r[1].long)
            assertEquals(r[3].boolean, repair.allow(r[2].int, r[1].long))
        }
    }
}
