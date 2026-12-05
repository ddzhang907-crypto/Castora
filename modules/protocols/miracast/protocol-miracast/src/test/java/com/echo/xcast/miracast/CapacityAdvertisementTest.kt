package com.echo.xcast.miracast

import com.echo.xcast.api.*
import com.echo.xcast.common.LogSink
import com.echo.xcast.miracast.platform.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test

class CapacityAdvertisementTest {
    @Test fun tenthPeerReportsCapacityAndRemovesOnlyTheNewPhysicalPeer() = runBlocking {
        val rejected = CompletableDeferred<P2pPeer>()
        val notices = java.util.concurrent.atomic.AtomicInteger()
        val tenth = P2pPeer("aa:bb:cc:dd:ee:10", null, "Tenth phone", 7236)
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(P2pGroup("test-p2p",
                java.net.InetAddress.getLoopbackAddress(), listOf(tenth), epoch = 1)))
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) { assertFalse(value) }
            override suspend fun remove(peer: P2pPeer) { rejected.complete(peer) }
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE,
            MutableStateFlow(RenderCapacity(9, 9, 9, 9)), NeighborReader { "" })
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand): CommandResult = error("No media or existing session may be changed")
                override fun reportCapacityExceeded() { notices.incrementAndGet() }
            })
            assertEquals(tenth, withTimeout(3000) { rejected.await() })
            assertEquals(1, notices.get())
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
        } finally { adapter.stop() }
    }
    @Test fun remoteDepartureRetainsGroupAndSamePhoneCanStartANewSession() = runBlocking<Unit> {
        val begins = kotlinx.coroutines.channels.Channel<RequestContext>(8)
        val releases = kotlinx.coroutines.channels.Channel<P2pPeerRelease>(8)
        val phone = P2pPeer("aa:bb:cc:dd:ee:01", null, "phone", 7236, connectedAtMs = System.nanoTime() / 1_000_000)
        val group = P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), listOf(phone), epoch = 1)
        val starts = java.util.concurrent.atomic.AtomicInteger()
        val stops = java.util.concurrent.atomic.AtomicInteger()
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(group))
            override suspend fun start(name: String) { starts.incrementAndGet() }
            override suspend fun available(value: Boolean) = Unit
            override suspend fun remove(peer: P2pPeer) { error("Phone already left") }
            override suspend fun releasePeer(peer: P2pPeer, group: P2pGroupKey, graceful: Boolean,
                canReset: Boolean, retiredPeers: Collection<P2pPeer>, name: String): P2pPeerRelease {
                assertTrue(graceful)
                val result = releaseP2pPeer(peer, group, graceful, query = { state.value.group },
                    remove = { error("Phone already left") }, reset = { error("Do not rebuild") })
                releases.send(result)
                return result
            }
            override suspend fun stop() { stops.incrementAndGet() }
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)),
            NeighborReader { "" })
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Source required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.BeginStartup) { begins.send(context); awaitCancellation() }
                    assertEquals(CastCommand.EndSession, command)
                    return CommandResult.Accepted
                }
            })
            val first = withTimeout(2000) { begins.receive() }
            platform.state.value = P2pState(group.copy(peers = emptyList()))
            assertEquals(P2pPeerRelease.DEPARTED, withTimeout(2000) { releases.receive() })
            platform.state.value = P2pState(group.copy(peers = listOf(phone.copy(connectedAtMs = phone.connectedAtMs!! + 1))))
            val second = withTimeout(2000) { begins.receive() }
            assertNotEquals(first.source, second.source)
            assertNotEquals(first.startupId, second.startupId)
            platform.state.value = P2pState(group.copy(peers = emptyList()))
            assertEquals(P2pPeerRelease.DEPARTED, withTimeout(2000) { releases.receive() })
            assertEquals(1, starts.get())
            assertEquals(0, stops.get())
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
        } finally { adapter.stop() }
    }

    @Test fun rejoinWhileOldCleanupIsSuspendedIsAdmittedWithoutRemovingNewPresence() = runBlocking<Unit> {
        val begins = kotlinx.coroutines.channels.Channel<RequestContext>(8)
        val checking = CompletableDeferred<Unit>()
        val continueCheck = CompletableDeferred<Unit>()
        val phone = P2pPeer("aa:bb:cc:dd:ee:01", null, "phone", 7236, connectedAtMs = System.nanoTime() / 1_000_000)
        val group = P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), listOf(phone), epoch = 1)
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(group))
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) = Unit
            override suspend fun remove(peer: P2pPeer) { error("New presence") }
            override suspend fun releasePeer(peer: P2pPeer, group: P2pGroupKey, graceful: Boolean,
                canReset: Boolean, retiredPeers: Collection<P2pPeer>, name: String): P2pPeerRelease {
                checking.complete(Unit)
                continueCheck.await()
                return releaseP2pPeer(peer, group, graceful, query = { state.value.group },
                    remove = { error("New presence") }, reset = { error("New presence") })
            }
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)),
            NeighborReader { "" })
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Source required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.BeginStartup) { begins.send(context); awaitCancellation() }
                    assertEquals(CastCommand.EndSession, command)
                    return CommandResult.Accepted
                }
            })
            val first = withTimeout(2000) { begins.receive() }
            platform.state.value = P2pState(group.copy(peers = emptyList()))
            withTimeout(2000) { checking.await() }
            platform.state.value = P2pState(group.copy(peers = listOf(phone.copy(connectedAtMs = phone.connectedAtMs!! + 1))))
            continueCheck.complete(Unit)
            val second = withTimeout(2000) { begins.receive() }
            assertNotEquals(first.source, second.source)
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
        } finally { continueCheck.complete(Unit); adapter.stop() }
    }

    @Test fun addressReadRunsDuringAdmissionAndRejectionCancelsTheReader() = runBlocking<Unit> {
        val availability = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val reading = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val peer = P2pPeer("a0:11:22:33:44:55", null, "phone", 7236)
        val group = P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), listOf(peer))
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(group))
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) { availability += value }
            override suspend fun remove(peer: P2pPeer) = Unit
            override suspend fun removeIndividually(peer: P2pPeer) = true
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)),
            NeighborReader {
                reading.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            })
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    when (command) {
                        is CastCommand.BeginStartup -> {
                            withTimeout(3000) { reading.await() }
                            return CommandResult.Rejected(RejectReason.BUSY, "fixture admission rejected")
                        }
                        CastCommand.EndSession -> ended.complete(Unit)
                        is CastCommand.AbortStartup -> Unit
                        else -> fail("No media or connection progress before admission: $command")
                    }
                    return CommandResult.Accepted
                }
            })
            withTimeout(5000) { stopped.await(); ended.await() }
            assertTrue(reading.isCompleted)
        } finally { adapter.stop() }
        assertEquals(ReceiverState.STOPPED, adapter.receiverState.value)
        val withdrawn = availability.indexOf(false)
        assertTrue("Available before shutdown", withdrawn > 0)
        assertFalse("Shutdown must keep the receiver unavailable", true in availability.drop(withdrawn))
    }

    @Test fun replacementGroupRetiresOldStartupBeforeReadmittingTheSameDevice() = runBlocking<Unit> {
        val begins = kotlinx.coroutines.channels.Channel<RequestContext>(8)
        val ends = java.util.concurrent.CopyOnWriteArrayList<RequestContext>()
        val device = P2pPeer("a0:11:22:33:44:55", null, "phone", 7236)
        val group = P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), listOf(device), epoch = 1)
        var removals = 0
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(group))
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) = Unit
            override suspend fun remove(peer: P2pPeer) { removals++ }
            override suspend fun removeIndividually(peer: P2pPeer): Boolean { removals++; return true }
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)),
            NeighborReader { "" })
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Identity required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    when (command) {
                        is CastCommand.BeginStartup -> { begins.send(context); awaitCancellation() }
                        CastCommand.EndSession -> ends += context
                        else -> fail("Unexpected command $command")
                    }
                    return CommandResult.Accepted
                }
            })
            val old = withTimeout(2000) { begins.receive() }
            platform.state.value = P2pState(group.copy(epoch = 2))
            val fresh = withTimeout(2000) { begins.receive() }
            assertNotEquals(old.source, fresh.source)
            assertNotEquals(old.startupId, fresh.startupId)
            assertEquals(listOf(old), ends.toList())
            assertEquals(0, removals) // Delayed Ended from epoch 1 must not remove a peer in epoch 2.
        } finally { adapter.stop() }
        assertEquals(2, ends.size)
    }

    @Test fun channelChangeWaitsForEveryPreparingSourceAndResynchronizesAdvertisement() = runBlocking<Unit> {
        val attempts = kotlinx.coroutines.channels.Channel<RequestContext>(8)
        val removals = MutableStateFlow(0)
        val changes = MutableStateFlow(0)
        val advertisements = MutableStateFlow(0)
        val emptyGroup = P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), emptyList())
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState(emptyGroup))
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) { advertisements.value++ }
            override suspend fun remove(peer: P2pPeer) = Unit
            override suspend fun removeIndividually(peer: P2pPeer): Boolean { removals.value++; return true }
            override suspend fun applyPendingChannelIfIdle(): Boolean {
                assertEquals(2, removals.value)
                state.value = P2pState(emptyGroup)
                changes.value++
                return true
            }
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)))
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Source required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.BeginStartup) { attempts.send(context); awaitCancellation() }
                    return CommandResult.Accepted
                }
            })
            val devices = listOf(P2pPeer("aa:bb:cc:dd:ee:01", null, "one", 7236),
                P2pPeer("aa:bb:cc:dd:ee:02", null, "two", 7236))
            platform.state.value = P2pState(emptyGroup.copy(peers = devices), pendingChannelChange = true)
            withTimeout(2000) { repeat(2) { attempts.receive() } }
            assertEquals(0, changes.value)
            platform.state.value = P2pState(emptyGroup.copy(peers = devices.takeLast(1)), pendingChannelChange = true)
            withTimeout(2000) { removals.first { it == 1 } }
            assertEquals(0, changes.value)
            val before = advertisements.value
            platform.state.value = P2pState(emptyGroup, pendingChannelChange = true)
            withTimeout(2000) { changes.first { it == 1 }; advertisements.first { it > before } }
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
        } finally { adapter.stop() }
    }

    @Test fun idleReceiverAppliesChannelChangeAndReportsRebuildFailure() = runBlocking<Unit> {
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState())
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) = Unit
            override suspend fun remove(peer: P2pPeer) = Unit
            override suspend fun applyPendingChannelIfIdle(): Boolean = error("all channels rejected")
            override suspend fun stop() = Unit
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)))
        try {
            adapter.start(CommandSink { error("No source expected") })
            platform.state.value = P2pState(P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(), emptyList()),
                pendingChannelChange = true)
            withTimeout(2000) { adapter.receiverState.first { it == ReceiverState.FAILED } }
            assertEquals("all channels rejected", adapter.diagnostic.value)
        } finally { adapter.stop() }
    }

    @Test fun pendingP2pPeersPrepareBeforeResolutionAndLegacyCleanupPreservesOtherPeer() = runBlocking<Unit> {
        val attempts = kotlinx.coroutines.channels.Channel<Pair<CastCommand, RequestContext>>(8)
        val removals = MutableStateFlow(0)
        val starts = MutableStateFlow(0)
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState())
            override suspend fun start(name: String) { starts.value++ }
            override suspend fun available(value: Boolean) = Unit
            override suspend fun remove(peer: P2pPeer) = Unit
            override suspend fun removeIndividually(peer: P2pPeer): Boolean { removals.value++; return false }
            override suspend fun stop() { state.value = P2pState() }
        }
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, MutableStateFlow(RenderCapacity(8, 4)))
        try {
            adapter.start(object : CommandSink {
                override suspend fun submit(command: CastCommand) = error("Source required")
                override suspend fun submit(command: CastCommand, context: RequestContext): CommandResult {
                    if (command is CastCommand.BeginStartup) {
                        attempts.send(command to context)
                        awaitCancellation() // No address lookup or media has happened yet.
                    }
                    assertEquals(CastCommand.EndSession, command)
                    return CommandResult.Accepted
                }
            })
            platform.state.value = P2pState(P2pGroup("test-p2p", java.net.InetAddress.getLoopbackAddress(),
                listOf(P2pPeer("aa:bb:cc:dd:ee:01", null, "one", 7236), P2pPeer("aa:bb:cc:dd:ee:02", null, "two", 7236))))
            val peers = withTimeout(2000) { listOf(attempts.receive(), attempts.receive()) }
            suspend fun close(index: Int) {
                val (command, context) = peers[index]
                val request = (command as CastCommand.BeginStartup).request
                assertEquals(RenderInputKind.CONTAINER, request.hint.input)
                adapter.disconnect(DisconnectTarget(SessionId("pending-$index"), SessionOwner(adapter.id, context.source),
                    request.id), DisconnectReason.STARTUP_TIMEOUT)
            }
            close(0)
            withTimeout(2000) { removals.first { it == 1 } }
            assertEquals(1, starts.value)
            close(1)
            withTimeout(2000) { starts.first { it == 2 } }
        } finally { adapter.stop() }
    }
    @Test fun resourceRetirementRestoresAdvertisementWithoutAnySessionPublish() = runBlocking {
        val advertised = MutableStateFlow<Boolean?>(null)
        val platform = object : P2pPlatform {
            override val state = MutableStateFlow(P2pState())
            override suspend fun start(name: String) = Unit
            override suspend fun available(value: Boolean) { advertised.value = value }
            override suspend fun remove(peer: P2pPeer) = Unit
            override suspend fun stop() = Unit
        }
        val capacity = MutableStateFlow(RenderCapacity(8, 4, 4, 4))
        val adapter = MiracastProtocolAdapter(platform, "test", LogSink.NONE, capacity)
        try {
            adapter.start(CommandSink { error("No source should be submitted") })
            withTimeout(2000) { advertised.first { it == false } }
            capacity.value = RenderCapacity(8, 4, 3, 3)
            withTimeout(2000) { advertised.first { it == true } }
            capacity.value = RenderCapacity(8, 4, 8, 3)
            withTimeout(2000) { advertised.first { it == false } }
            assertEquals(ReceiverState.LISTENING, adapter.receiverState.value)
        } finally { adapter.stop() }
    }
}
