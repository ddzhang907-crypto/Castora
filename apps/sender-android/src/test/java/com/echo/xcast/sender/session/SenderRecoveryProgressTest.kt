package com.echo.xcast.sender.session

import com.echo.xcast.wire.adaptive.FrameSendBudget
import com.echo.xcast.wire.NetworkFeedback
import com.echo.xcast.wire.adaptive.TransportBudget
import org.junit.Assert.*
import org.junit.Test

class SenderRecoveryProgressTest {
    @Test fun localGraceMustFitWholeQueueAndCannotSlideItsDeadline() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(), 350_000, 0, false)
        // Current frame fits; its queued successors do not.
        assertNull(progress.burstDeadline(0, 400_000, null, 600_000))
        assertEquals(500_000L, progress.burstDeadline(0, 400_000, null, 450_000))
        progress.observe(playback(), 450_000, 0, false)
        assertNull(progress.burstDeadline(200_000, 470_000, null, 510_000))
        progress.observeLocalQueue(10, 90_000)
        assertNull(progress.burstDeadline(200_000, 470_000, null, 510_000))
        progress.observeLocalQueue(1, 120_000)
        assertNull(progress.burstDeadline(200_000, 470_000, null, 510_000))
        progress.observeLocalQueue(1, 90_000)
        assertEquals(700_000L, progress.burstDeadline(200_000, 470_000, null, 510_000))
    }

    @Test fun weakTransportCannotAuthorizeOldLocalFramesButRecoveryBudgetIsSeparate() {
        val now = 1_000_000L
        val admitted = FrameSendBudget.admit(0, now, now + 10_000, false, true, transport = TransportBudget.WEAK)
        assertNotNull(admitted)
        assertNull(SenderRecoveryProgress.capLocalDeadline(0, now + 10_000, admitted))
        assertEquals(500_000L, SenderRecoveryProgress.capLocalDeadline(0, 495_000, 900_000))
        assertNull(SenderRecoveryProgress.capLocalDeadline(0, 495_001, 900_000))
        assertNull(SenderRecoveryProgress.capLocalDeadline(0, 100_000, null))
        val progress = SenderRecoveryProgress()
        progress.observe(playback(), now, 0, false)
        assertNull(progress.burstDeadline(now - 1_334_641, now, null, now + 8_023))
        assertEquals(4_000_000L, progress.burstDeadline(0, now, 3_000_000, now + 1_000_000))
    }

    private fun playback(decoded: Long = 10, windowMs: Long = 500, receiveUs: Long = 0,
        decodeUs: Long = 0, expired: Long = 0) = NetworkFeedback(1, 1, 200, 20, 20, 20_000,
        expiredAu = expired, receiveQueueUs = receiveUs, decodeQueueUs = decodeUs,
        decoded = decoded, playbackWindowMs = windowMs)

    @Test fun decodedWhileQueuedThenDrainedFrameEscapesExpiredWindowWithoutNewPlaybackReport() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(), 800_000, 100_000, false)
        assertFalse(progress.caughtUp(800_000, 8, 180_000))
        progress.observe(playback(0, 0), 990_000, 100_000, false)
        // Recorded failure: frame only 2ms old, old recovery already expired by ~4ms.
        val now = 1_004_304L; val enqueued = now - 2_464
        assertNull(FrameSendBudget.admit(enqueued, now, now, false, true, 1_000_000, TransportBudget.WEAK))
        assertTrue(progress.caughtUp(now, 1, now - enqueued))
        assertNotNull(FrameSendBudget.admit(enqueued, now, now, false, true, null, TransportBudget.WEAK))
        // Completing recovery cannot authorize a genuinely old frame or a huge new burst.
        assertFalse(progress.caughtUp(now, 1, 600_001))
        val expired = TransportBudget.WEAK.receiverUs + 1
        assertNull(FrameSendBudget.admit(0, expired, expired, false, true, null, TransportBudget.WEAK))
    }

    @Test fun missingStaleOrPreIdrEvidenceCannotReleaseRecovery() {
        val progress = SenderRecoveryProgress()
        assertFalse(progress.caughtUp(0, 1, 0))
        progress.observe(playback(), 50_000, 100_000, false)
        assertFalse(progress.caughtUp(100_000, 1, 0))
        progress.observe(playback(), 200_000, 100_000, false)
        assertFalse(progress.caughtUp(700_001, 1, 0)) // no fresh receiver report
        progress.observe(playback(0, 0), 1_200_001, 100_000, false)
        assertFalse(progress.caughtUp(1_200_001, 1, 0)) // empty reports never refresh decode evidence
    }

    @Test fun actualDecoderPressureAndCurrentAuStayInsideCatchUpCheck() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(decodeUs = 150_000), 300_000, 100_000, false)
        progress.observe(playback(0, 0), 400_000, 100_000, false)
        assertFalse(progress.caughtUp(400_000, 1, 2_000))
        progress.observe(playback(), 500_000, 100_000, false)
        assertFalse(progress.caughtUp(500_000, 4, 2_000)) // three queued plus the AU already dequeued
        assertFalse(progress.caughtUp(500_000, 1, 140_000)) // pacing time counts too
        assertTrue(progress.caughtUp(500_000, 3, 30_000))
        progress.observe(playback(0, 0, receiveUs = 120_000), 600_000, 100_000, false)
        assertFalse(progress.caughtUp(600_000, 1, 2_000))
    }

    @Test fun lossAndReferenceChainChangesInvalidateSavedDecodeEvidence() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(), 300_000, 100_000, false)
        progress.observe(playback(), 400_000, 100_000, true)
        assertFalse(progress.caughtUp(400_000, 1, 0))
        progress.observe(playback(), 500_000, 100_000, false)
        assertTrue(progress.caughtUp(500_000, 1, 0))
        progress.reset() // pause, video generation change, retained IDR or hard recovery
        progress.observe(playback(0, 0), 600_000, 550_000, false)
        assertFalse(progress.caughtUp(600_000, 1, 0))
        progress.observe(playback(), 700_000, 550_000, false)
        progress.observe(playback(expired = 1), 800_000, 550_000, false)
        assertFalse(progress.caughtUp(800_000, 1, 0))
    }

    @Test fun recordedStaleLocalFramesCannotBorrowSecondsOfGrace() {
        for ((age, send) in listOf(806_054L to 32_283L, 746_895L to 113_427L, 756_389L to 46_710L)) {
            val progress = SenderRecoveryProgress()
            val now = 2_000_000L; val enqueued = now - age
            progress.observe(playback(), now - 100_000, 100_000, false)
            assertNull(FrameSendBudget.admit(enqueued, now, now + send, false, true,
                transport = TransportBudget.TOLERANT))
            assertNull(progress.burstDeadline(enqueued, now, null, now + send))
            assertNull(progress.burstDeadline(enqueued, enqueued + 3_000_000, null, enqueued + 3_010_000))
        }
    }

    @Test fun recordedRecoveryTailCanDrainButCannotKeepExtendingTheWindow() {
        val progress = SenderRecoveryProgress()
        val originalEnd = 3_000_000L; val now = originalEnd - 17_976
        val enqueued = now - 465_587; val completion = now + 18_222
        progress.observe(playback(), now - 100_000, 100_000, false)
        assertNull(FrameSendBudget.admit(enqueued, now, completion, false, true,
            originalEnd, TransportBudget.TOLERANT))
        val tailEnd = requireNotNull(progress.burstDeadline(enqueued, now, originalEnd, now + 300_000))
        assertEquals(4_000_000L, tailEnd)
        assertNotNull(FrameSendBudget.admit(enqueued, now, completion, false, true, tailEnd, TransportBudget.TOLERANT))
        progress.observe(playback(), 3_600_000, 100_000, false)
        // Already past the old 500ms allowance, but the entire tail can still finish.
        assertEquals(tailEnd, progress.burstDeadline(3_200_000, 3_600_000, originalEnd, 3_950_000))
        assertNull(progress.burstDeadline(3_300_000, 3_990_000, originalEnd, 4_000_000))
        progress.observe(playback(), 4_000_000, 100_000, false)
        assertNull(progress.burstDeadline(3_900_000, 4_000_000, originalEnd, 4_010_000))
    }

    @Test fun tailGraceNeedsCapacityForAllQueuedFramesNotJustCurrentFrame() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(), 2_900_000, 100_000, false)
        assertNull(progress.burstDeadline(2_500_000, 2_990_000, 3_000_000, 4_000_000))
        assertEquals(4_000_000L, progress.burstDeadline(2_500_000, 2_990_000, 3_000_000, 3_700_000))
    }

    @Test fun missingStaleOrDamagedFeedbackCannotAuthorizeLocalQueueGrace() {
        val progress = SenderRecoveryProgress()
        assertNull(progress.burstDeadline(0, 900_000, null, 920_000))
        progress.observe(playback(), 800_000, 100_000, false)
        assertNotNull(progress.burstDeadline(800_000, 900_000, null, 920_000))
        assertNull(progress.burstDeadline(0, 1_300_001, null, 1_320_001))
        progress.observe(playback(0, 0), 1_900_000, 100_000, false)
        assertNull(progress.burstDeadline(0, 1_900_000, null, 1_920_000))
        progress.observe(playback(), 2_000_000, 100_000, true)
        assertNull(progress.burstDeadline(0, 2_000_000, null, 2_020_000))
        progress.observe(playback(), 2_100_000, 100_000, false)
        progress.reset()
        assertNull(progress.burstDeadline(0, 2_200_000, null, 2_220_000))
    }

    @Test fun severeReceiverBacklogDoesNotBorrowMoreLocalWaitingTime() {
        for ((receive, decode) in listOf(500_001L to 0L, 0L to 500_001L)) {
            val progress = SenderRecoveryProgress()
            progress.observe(playback(receiveUs = receive, decodeUs = decode), 800_000, 100_000, false)
            assertNull(progress.burstDeadline(0, 900_000, null, 920_000))
        }
    }

    @Test fun diagnosticsDistinguishMissingStaleAndDamagedDecodeEvidence() {
        val progress = SenderRecoveryProgress()
        fun detail(now: Long): String {
            var result = ""
            assertNull(progress.burstDeadline(0, now, 3_000_000, now + 20_000) { result = it })
            return result
        }
        assertTrue(detail(900_000).contains("graceReason=feedback_missing"))
        progress.observe(playback(0, 0), 900_000, 100_000, false)
        assertTrue(detail(900_000).contains("graceReason=decode_missing"))
        progress.observe(playback(), 1_000_000, 100_000, false)
        assertTrue(detail(1_500_001).contains("graceReason=feedback_stale"))
        progress.observe(playback(0, 0), 2_000_001, 100_000, false)
        val stale = detail(2_000_001)
        assertTrue(stale.contains("graceReason=decode_stale"))
        assertTrue(stale.contains("proofDecodedAgeUs=1000001"))
        progress.observe(playback(), 2_100_000, 100_000, true)
        assertTrue(detail(2_100_000).contains("decodeEvidence=damaged"))
        progress.reset()
        assertTrue(detail(2_200_000).contains("decodeEvidence=missing"))
    }

    @Test fun diagnosticsExposeBacklogAndFixedTailBudget() {
        val progress = SenderRecoveryProgress()
        fun detail(now: Long, completion: Long = now + 20_000): String {
            var result = ""
            assertNull(progress.burstDeadline(0, now, 3_000_000, completion) { result = it })
            return result
        }
        progress.observe(playback(receiveUs = 500_001), 2_900_000, 100_000, false)
        assertTrue(detail(2_900_000).contains("graceReason=receive_backlog"))
        progress.observe(playback(decodeUs = 500_001), 2_900_000, 100_000, false)
        val backlog = detail(2_900_000)
        assertTrue(backlog.contains("graceReason=decode_backlog"))
        assertTrue(backlog.contains("proofDecodeQueueUs=500001"))
        assertTrue(backlog.contains("decodeQueueState=hard_backlog"))
        progress.observe(playback(), 2_900_000, 100_000, false)
        val tail = detail(2_990_000, 4_010_000)
        assertTrue(tail.contains("graceReason=tail_over_budget"))
        assertTrue(tail.contains("tailSendUs=1020000"))
        assertTrue(tail.contains("tailSlackUs=-15000"))
        progress.observe(playback(), 4_000_000, 100_000, false)
        assertTrue(detail(4_000_000).contains("graceReason=grace_expired"))
        var eligible = ""
        progress.observe(playback(), 3_600_000, 100_000, false)
        assertEquals(4_000_000L, progress.burstDeadline(3_000_000, 3_600_000, 3_000_000, 3_900_000) { eligible = it })
        assertTrue(eligible.contains("graceReason=eligible"))
    }

    @Test fun recordedRejectionsTolerateSmallQueuesButKeepTheWholeTailDeadline() {
        data class Case(val age: Long, val send: Long, val remaining: Long, val tail: Long,
            val receive: Long, val decode: Long, val feedbackAge: Long, val decodedAge: Long)
        val cases = listOf(
            Case(262_789, 24_458, 26_217, 316_226, 29_839, 100_107, 56_045, 56_045),
            Case(428_167, 20_136, 8_607, 476_615, 6_335, 42_277, 17_535, 189_313),
            Case(972_564, 14_661, 8_495, 836_401, 40_061, 0, 46_924, 604_354),
            Case(785_381, 40_824, 41_475, 1_078_671, 38_112, 0, 182_177, 182_177),
        )
        for ((index, c) in cases.withIndex()) {
            val progress = SenderRecoveryProgress()
            val now = 5_000_000L; val end = now + c.remaining
            progress.observe(playback(receiveUs = c.receive, decodeUs = c.decode), now - c.decodedAge, 100_000, false)
            if (c.feedbackAge < c.decodedAge)
                progress.observe(playback(0, 0, receiveUs = c.receive), now - c.feedbackAge, 100_000, false)
            assertNull(FrameSendBudget.admit(now - c.age, now, now + c.send, false, true, end, TransportBudget.WEAK))
            var detail = ""
            val deadline = progress.burstDeadline(now - c.age, now, end, now + c.tail) { detail = it }
            if (index < 3) {
                assertEquals(end + 1_000_000, deadline)
                assertNotNull(FrameSendBudget.admit(now - c.age, now, now + c.send, false, true, deadline, TransportBudget.WEAK))
            } else {
                assertNull(deadline)
                assertTrue(detail.contains("graceReason=tail_over_budget"))
                assertTrue(detail.contains("tailSlackUs=-42196"))
            }
        }
    }

    @Test fun risingStableOrSingleFallingLargeQueuesCannotBorrowGrace() {
        for (decoder in listOf(false, true)) {
            for (ages in listOf(listOf(180_000L, 240_000L, 320_000L),
                listOf(220_000L, 220_000L, 220_000L), listOf(300_000L, 300_000L, 200_000L))) {
                val progress = SenderRecoveryProgress()
                for ((index, age) in ages.withIndex()) {
                    progress.observe(playback(receiveUs = if (decoder) 0 else age, decodeUs = if (decoder) age else 0),
                        1_000_000L + index * 500_000, 100_000, false)
                }
                assertNull(progress.burstDeadline(0, 2_000_000, 3_000_000, 2_100_000))
            }
        }
    }

    @Test fun largerQueuesNeedTwoTimedDecreasesAndFreshDecodeProgress() {
        for (decoder in listOf(false, true)) {
            val progress = SenderRecoveryProgress()
            fun observe(age: Long, now: Long) = progress.observe(
                playback(receiveUs = if (decoder) 0 else age, decodeUs = if (decoder) age else 0), now, 100_000, false)
            observe(700_000, 1_000_000)
            observe(480_000, 1_500_000)
            assertNull(progress.burstDeadline(0, 1_500_000, 3_000_000, 1_600_000))
            observe(300_000, 2_000_000)
            var detail = ""
            assertEquals(4_000_000L, progress.burstDeadline(0, 2_000_000, 3_000_000, 2_100_000) { detail = it })
            assertTrue(detail.contains("${if (decoder) "decode" else "receive"}QueueState=draining"))
            observe(300_000, 2_500_000) // A queue that stops draining must prove progress again.
            assertNull(progress.burstDeadline(0, 2_500_000, 3_000_000, 2_600_000))
        }
    }

    @Test fun emptyPlaybackWindowsAndBatchedReportsCannotFabricateQueueDrain() {
        val progress = SenderRecoveryProgress()
        progress.observe(playback(decodeUs = 400_000), 1_000_000, 100_000, false)
        progress.observe(playback(decodeUs = 300_000), 1_500_000, 100_000, false)
        progress.observe(playback(0, 0), 1_700_000, 100_000, false)
        assertNull(progress.burstDeadline(0, 1_700_000, 3_000_000, 1_800_000))
        progress.observe(playback(decodeUs = 200_000), 2_000_000, 100_000, false)
        assertNotNull(progress.burstDeadline(0, 2_000_000, 3_000_000, 2_100_000))
        progress.observe(playback(0, 500, decodeUs = 180_000), 2_500_000, 100_000, false)
        assertNull(progress.burstDeadline(0, 2_500_000, 3_000_000, 2_600_000))
        progress.reset()
        for (age in listOf(400_000L, 300_000L, 200_000L))
            progress.observe(playback(receiveUs = age), 2_600_000, 100_000, false)
        assertNull(progress.burstDeadline(0, 2_600_000, 3_000_000, 2_700_000))
    }

    @Test fun damageAndFeedbackGapsCannotReuseAnOldDrainingTrend() {
        for (damage in listOf(false, true)) {
            val progress = SenderRecoveryProgress()
            progress.observe(playback(receiveUs = 500_000), 1_000_000, 100_000, false)
            progress.observe(playback(receiveUs = 400_000), 1_500_000, 100_000, false)
            progress.observe(playback(receiveUs = 300_000), 2_000_000, 100_000, false)
            assertNotNull(progress.burstDeadline(0, 2_000_000, 3_000_000, 2_100_000))
            if (damage) progress.observe(playback(receiveUs = 250_000), 2_100_000, 100_000, true)
            val now = if (damage) 2_200_000L else 3_100_001L
            progress.observe(playback(receiveUs = 200_000), now, 100_000, false)
            assertNull(progress.burstDeadline(0, now, 3_000_000, now + 20_000))
        }
    }
}
