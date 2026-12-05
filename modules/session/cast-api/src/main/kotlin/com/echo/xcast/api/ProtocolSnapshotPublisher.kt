package com.echo.xcast.api

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel

/** Ordered bounded handoff. Overflow is explicit failure, never a silently lost removal/error. */
class ProtocolSnapshotPublisher(scope: CoroutineScope, private val failed: (Throwable) -> Unit,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val publish: (CastSnapshot) -> Unit) {
    private val queue = Channel<CastSnapshot>(128)
    private val job = scope.launch(dispatcher) {
        try { for (snapshot in queue) publish(snapshot) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { failed(failure) }
        finally { queue.cancel() }
    }
    fun offer(snapshot: CastSnapshot) {
        if (!queue.trySend(snapshot).isSuccess) failed(IllegalStateException("Protocol publication queue overloaded"))
    }
    suspend fun close() { queue.cancel(); job.cancelAndJoin() }
}
