package com.echo.xcast.miracast

import com.echo.xcast.api.*
import java.net.InetAddress
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class IpReceiverStartupTest {
    @Test fun directIpWaitsForCastLifecycleCommitBeforeRequestingAdmission() = runBlocking {
        val ip = InetAddress.getLoopbackAddress()
        val receiver = IpMiracastReceiver(ip, ip)
        val began = CompletableDeferred<Unit>()
        try {
            receiver.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Context required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.BeginStartup) { began.complete(Unit); awaitCancellation() }
                    return CommandResult.Accepted
                }
            })
            assertEquals(ReceiverState.LISTENING, receiver.receiverState.value)
            receiver.publish(CastSnapshot(receiver = ReceiverState.STARTING))
            assertNull(withTimeoutOrNull(100) { began.await() })
            receiver.publish(CastSnapshot(running = true, protocols = mapOf(receiver.id to ReceiverState.LISTENING)))
            withTimeout(2000) { began.await() }
        } finally { receiver.stop() }
        assertEquals(ReceiverState.STOPPED, receiver.receiverState.value)
    }
}
