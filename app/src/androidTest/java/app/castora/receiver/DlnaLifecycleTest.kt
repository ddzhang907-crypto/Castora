package app.castora.receiver

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import app.castora.core.ReceiverPhase
import app.castora.core.Reception
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DlnaLifecycleTest {
    @Test fun repeatedNativeListenersReturnTheirSocketsAfterStop() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CastoraApplication
        val host = app.receiving
        val previous = host.enabled.value
        fun sockets() = File("/proc/self/fd").listFiles().orEmpty().count {
            runCatching { Os.readlink(it.path).startsWith("socket:") }.getOrDefault(false)
        }
        withContext(Dispatchers.Main) { host.enable(false); host.enter() }
        try {
            var warmSockets = 0
            repeat(16) { round ->
                withContext(Dispatchers.Main) { host.enable(true) }
                withTimeout(10000) { host.receiver.state.first { it.reception == Reception.Ready } }
                withContext(Dispatchers.Main) { host.enable(false) }
                withTimeout(10000) { host.receiver.state.first { it.phase == ReceiverPhase.Stopped } }
                if (round == 1) warmSockets = sockets()
                if (round >= 2) assertTrue("unreleased sockets after restart", sockets() <= warmSockets + 3)
            }
            assertTrue(host.receiver.state.value.sessions.isEmpty())
        } finally {
            withContext(Dispatchers.Main) { host.leave(); host.enable(previous) }
        }
    }
}
