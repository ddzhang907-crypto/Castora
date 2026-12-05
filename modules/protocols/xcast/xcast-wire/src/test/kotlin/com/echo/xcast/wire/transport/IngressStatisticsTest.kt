package com.echo.xcast.wire.transport

import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.ReceivePressure
import com.echo.xcast.wire.Rtcp
import com.echo.xcast.wire.RtcpPacket
import com.echo.xcast.wire.adaptive.FrameSendBudget

import org.junit.Assert.*
import org.junit.Test

class IngressStatisticsTest {
    @Test fun receiveWindowSeparatesKernelAndApplicationWaitAndCountsOnlyNewDrops() {
        val stats = IngressStatistics()
        stats.packet(1000, 6000, 8000, 3, true)
        stats.packet(3000, 10000, 14000, 3, true)
        assertEquals(ReceivePressure(6000, 3000, 3, true), stats.snapshot())
        stats.reported()
        stats.packet(20000, 20000, 21000, 4, false)
        assertEquals(ReceivePressure(0, 1000, 1, false), stats.snapshot())
        assertEquals(4, stats.totalDrops)
    }

    @Test fun optionalIngressReportPreservesLegacyAppAndSkipsUnknownExtensionVersion() {
        val app = NetworkFeedback(1, 3, 200, 10, 10, 12000)
        val ingress = RtcpPacket.Ingress(9, 1, 3, ReceivePressure(1000, 2000, 0, true))
        val bytes = Rtcp.compound(RtcpPacket.Receiver(9, emptyList()), RtcpPacket.Cname(9, "x"), RtcpPacket.App(9, app), ingress)
        assertEquals(app, Rtcp.parse(bytes)!!.filterIsInstance<RtcpPacket.App>().single().stats)
        assertEquals(ingress, Rtcp.parse(bytes)!!.last())
        val unknown = bytes.copyOf().apply { this[size - 40 + 15] = 2 }
        assertEquals(app, Rtcp.parse(unknown)!!.filterIsInstance<RtcpPacket.App>().single().stats)
        assertTrue(Rtcp.parse(unknown)!!.none { it is RtcpPacket.Ingress })
    }

    @Test fun frameAdmissionDoesNotShareIdrDeadlineAndLeavesTimeToCompleteAdmittedFragments() {
        assertNotNull(FrameSendBudget.admit(0, 0, 250000, true))
        assertNull(FrameSendBudget.admit(16667, 250000, 260000, false))
        val deadline = requireNotNull(FrameSendBudget.admit(0, 90000, 110000, false))
        assertEquals(165000L, deadline)
        assertNull(FrameSendBudget.admit(0, 0, 80000, false)) // exceeds receiver's ordinary assembly window
    }
}
