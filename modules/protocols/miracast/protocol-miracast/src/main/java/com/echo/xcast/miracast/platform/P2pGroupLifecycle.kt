package com.echo.xcast.miracast.platform

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

internal enum class P2pPeerRelease { DEPARTED, REMOVED, REBUILT, RETAINED, OBSOLETE }

/** Old-session cleanup must not remove a replacement group or a new presence of the same phone. */
internal fun P2pGroup.isCurrentPeer(group: P2pGroupKey, peer: P2pPeer): Boolean =
    key == group && peers.none { it.address == peer.address && peer.connectedAtMs != null &&
        it.connectedAtMs != null && it.connectedAtMs != peer.connectedAtMs }

internal fun P2pGroup.canResetAfter(group: P2pGroupKey, peer: P2pPeer, retiredPeers: Collection<P2pPeer>): Boolean =
    isCurrentPeer(group, peer) && peers.any { it.address == peer.address } &&
        peers.all { current -> retiredPeers.any { retired ->
            retired.address == current.address && isCurrentPeer(group, retired)
        } }

/**
 * RTSP normally closes before physical departure. Confirm absence twice, but do not wait on
 * failures/forced removal while the peer is still present. Query failures never prove departure.
 */
internal suspend fun releaseP2pPeer(
    peer: P2pPeer,
    group: P2pGroupKey,
    graceful: Boolean,
    query: suspend () -> P2pGroup?,
    remove: suspend () -> Boolean,
    reset: suspend () -> Boolean,
): P2pPeerRelease {
    val departure = withTimeoutOrNull(if (graceful) 1000L else 250L) {
        var absent = false
        while (true) {
            val current = query()
            if (current == null || !current.isCurrentPeer(group, peer)) return@withTimeoutOrNull P2pPeerRelease.OBSOLETE
            if (current.peers.none { it.address == peer.address }) {
                if (absent) return@withTimeoutOrNull P2pPeerRelease.DEPARTED
                absent = true
            } else {
                // A transient absence/rejoin is ambiguous: never kick this presence on behalf
                // of the old session. A confirmed observation change is handled as OBSOLETE.
                if (absent) return@withTimeoutOrNull P2pPeerRelease.RETAINED
                absent = false
                if (!graceful) break
            }
            delay(100)
        }
        null
    }
    currentCoroutineContext().ensureActive()
    if (departure != null) return departure
    val current = query()
    if (current == null || !current.isCurrentPeer(group, peer)) return P2pPeerRelease.OBSOLETE
    // Departure at the deadline needs the same second observation, never a blind remove.
    if (current.peers.none { it.address == peer.address }) {
        delay(100)
        val confirmed = query()
        if (confirmed == null || !confirmed.isCurrentPeer(group, peer)) return P2pPeerRelease.OBSOLETE
        if (confirmed.peers.none { it.address == peer.address }) return P2pPeerRelease.DEPARTED
        return P2pPeerRelease.RETAINED
    }
    val removed = try { remove() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { false }
    if (removed) return P2pPeerRelease.REMOVED
    return if (reset()) P2pPeerRelease.REBUILT else P2pPeerRelease.RETAINED
}

/** Explicit receiver startup replaces any existing group, including one left by a previous process. */
internal suspend fun <G> removeExistingP2pGroup(
    query: suspend () -> G?,
    takeOver: Boolean = true,
    remove: suspend (G) -> Unit,
): Boolean {
    val existing = query() ?: return false
    check(takeOver) { "An existing Wi-Fi Direct group is in use; explicit TAKE_OVER is required" }
    remove(existing)
    try {
        // The success callback only acknowledges the request. Wait for actual group teardown.
        withTimeout(5000) {
            while (query() != null) delay(100)
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        throw IllegalStateException("Existing Wi-Fi Direct group did not disappear after removal", timeout)
    }
    return true
}
