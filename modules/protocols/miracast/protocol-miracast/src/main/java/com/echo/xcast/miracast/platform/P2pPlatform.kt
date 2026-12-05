package com.echo.xcast.miracast.platform

import java.net.InetAddress
import kotlinx.coroutines.flow.StateFlow

internal data class P2pPeer(val address: String, val interfaceAddress: String?, val label: String, val rtspPort: Int,
    val connectedAtMs: Long? = null, val observation: String = "poll")
internal data class P2pGroup(
    val interfaceName: String,
    val localAddress: InetAddress,
    val peers: List<P2pPeer>,
    val epoch: Long = 0,
    val prefixLength: Int? = null,
    val isGroupOwner: Boolean = true,
    val ownerAddress: java.net.Inet4Address? = null,
) {
    val key: P2pGroupKey get() = P2pGroupKey(epoch, interfaceName, localAddress)
}
internal data class P2pGroupKey(val epoch: Long, val interfaceName: String, val localAddress: InetAddress)

/** A GC receives from the remote GO, never from itself or unrelated clients in that group. */
internal fun p2pGroupBlocksAdditionalSources(isGroupOwner: Boolean): Boolean = !isGroupOwner

internal fun <D> p2pSourceDevices(isGroupOwner: Boolean, owner: D?, clients: Collection<D>): List<D> =
    if (isGroupOwner) clients.toList() else listOfNotNull(owner)

/** Connection timestamps survive duplicate broadcasts/polls, but never a departure or group replacement. */
internal class P2pPeerObservations {
    private var key: P2pGroupKey? = null
    private var previous = emptyMap<String, P2pPeer>()
    fun observe(group: P2pGroupKey, peers: List<P2pPeer>, nowMs: Long, broadcastAtMs: Long?): List<P2pPeer> {
        if (key != group) { key = group; previous = emptyMap() }
        val result = peers.map { peer ->
            val old = previous[peer.address]
            peer.copy(connectedAtMs = old?.connectedAtMs ?: broadcastAtMs ?: nowMs,
                observation = old?.observation ?: if (broadcastAtMs != null) "broadcast" else "poll")
        }
        previous = result.associateBy { it.address }
        return result
    }
}
internal data class P2pState(
    val group: P2pGroup? = null,
    val failure: String? = null,
    val pendingChannelChange: Boolean = false,
)

internal interface P2pPlatform {
    val state: StateFlow<P2pState>
    suspend fun start(name: String)
    suspend fun available(value: Boolean)
    /** Caller has no live source tasks; implementation rechecks physical peers before replacing its group. */
    suspend fun applyPendingChannelIfIdle(): Boolean = false
    suspend fun remove(peer: P2pPeer)
    suspend fun removeIndividually(peer: P2pPeer): Boolean { remove(peer); return true }
    /** Android rechecks physical membership before retaining or replacing the expected group. */
    suspend fun releasePeer(peer: P2pPeer, group: P2pGroupKey, graceful: Boolean,
        canReset: Boolean, retiredPeers: Collection<P2pPeer>, name: String): P2pPeerRelease {
        if (removeIndividually(peer)) return P2pPeerRelease.REMOVED
        if (!canReset) return P2pPeerRelease.RETAINED
        stop(); start(name)
        return P2pPeerRelease.REBUILT
    }
    suspend fun stop()
}
