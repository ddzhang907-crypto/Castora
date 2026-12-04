package app.castora.receiver

import android.system.Os
import androidx.test.platform.app.InstrumentationRegistry
import app.castora.core.ReceiverPhase
import app.castora.core.CastProtocol
import app.castora.core.ListenerState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class DlnaLifecycleTest {
    @Test fun repeatedNativeListenersReturnTheirSocketsAfterStop() = exercise(CastProtocol.Dlna, 16)
    @Test fun airPlayReleasesItsMdnsAndControlSockets() = exercise(CastProtocol.AirPlay, 6)

    private fun exercise(protocol: CastProtocol, rounds: Int) = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CastoraApplication
        val host = app.receiving
        val previous = host.enabled.value
        val previousAir = host.airEnabled.value
        fun toggle(enable: Boolean) {
            if (protocol == CastProtocol.Dlna) host.enable(enable) else host.enableAir(enable)
        }
        fun sockets() = File("/proc/self/fd").listFiles().orEmpty().count {
            runCatching { Os.readlink(it.path).startsWith("socket:") }.getOrDefault(false)
        }
        withContext(Dispatchers.Main) { host.enable(false); host.enableAir(false); host.enter() }
        try {
            var warmSockets = 0
            repeat(rounds) { round ->
                withContext(Dispatchers.Main) { toggle(true) }
                withTimeout(10000) { host.receiver.state.first { it.protocols[protocol] == ListenerState.Listening } }
                withContext(Dispatchers.Main) { toggle(false) }
                withTimeout(10000) { host.receiver.state.first { it.phase == ReceiverPhase.Stopped } }
                if (round == 1) warmSockets = sockets()
                if (round >= 2) assertTrue("unreleased sockets after restart", sockets() <= warmSockets + 3)
            }
            assertTrue(host.receiver.state.value.sessions.isEmpty())
        } finally {
            withContext(Dispatchers.Main) { host.leave(); host.enable(previous); host.enableAir(previousAir) }
        }
    }
}
