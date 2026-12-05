package com.echo.xcast.sender.transport

import android.system.Os
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SenderTimerSlackDeviceTest {
    @Test fun workerCanRepairCoalescedTimersAndRestoreItsOwnState() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val report = executor.submit<String> {
                fun read() = Os.prctl(SenderTimerSlack.GET_TIMER_SLACK, 0, 0, 0, 0).toLong()
                fun write(value: Long) { Os.prctl(SenderTimerSlack.SET_TIMER_SLACK, value, 0, 0, 0) }
                fun waits(): LongArray = LongArray(48) {
                    val started = System.nanoTime()
                    LockSupport.parkNanos(1_000_000)
                    (System.nanoTime() - started) / 1000
                }.apply { sort() }
                val original = read()
                try {
                    write(40_000_000)
                    val before = waits()
                    val guard = SenderTimerSlack()
                    try {
                        guard.refresh(0)
                        assertTrue(read() in 1..SenderTimerSlack.MAX_SLACK_NS)
                        val after = waits()
                        write(40_000_000) // another transition to a background task profile
                        guard.refresh(200_000)
                        assertTrue(read() in 1..SenderTimerSlack.MAX_SLACK_NS)
                        "beforeP50Us=${before[24]} beforeP95Us=${before[45]} " +
                            "afterP50Us=${after[24]} afterP95Us=${after[45]}"
                    } finally {
                        guard.close()
                        assertEquals(40_000_000L, read())
                    }
                } finally { write(original) }
            }.get(20, TimeUnit.SECONDS)
            Log.i("XCastPacingTest", report)
            InstrumentationRegistry.getInstrumentation().targetContext.filesDir
                .resolve("sender-timer-slack-test.txt").writeText(report)
        } finally { executor.shutdownNow() }
    }
}
