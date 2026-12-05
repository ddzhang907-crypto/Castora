package app.castora.receiver

import androidx.test.platform.app.InstrumentationRegistry
import app.castora.core.CastProtocol
import app.castora.core.ListenerState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class MirrorListenerTest {
    @Test fun localListenerRegistersAndStops() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as CastoraApplication
        val host = withContext(Dispatchers.Main) { app.receiving }
        val previous = host.choice.value.protocols
        try {
            withContext(Dispatchers.Main) { host.enter(); host.select(setOf(CastProtocol.XCast)) }
            val ready = withTimeoutOrNull(12_000) {
                host.receiver.state.first { it.protocols[CastProtocol.XCast] == ListenerState.Listening }
            }
            assertNotNull("State ${host.receiver.state.value.protocols}; selected ${host.choice.value.protocols}; LAN ${host.hasLan.first()}", ready)
            withContext(Dispatchers.Main) { host.select(emptySet()) }
            withTimeout(6_000) { host.receiver.state.first { it.protocols[CastProtocol.XCast] == ListenerState.Stopped } }
            assertTrue(host.receiver.state.value.sessions.isEmpty())
        } finally {
            withContext(Dispatchers.Main) { host.select(previous); host.leave() }
            // Instrumentation may terminate the process immediately after the last assertion.
            app.getSharedPreferences("receiver", 0).edit().commit()
        }
    }
}
