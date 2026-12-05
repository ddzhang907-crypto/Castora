package com.echo.xcast.miracast.platform

import kotlinx.coroutines.CancellationException

internal data class WifiChannel(val number: Int, val is5Ghz: Boolean) {
    companion object {
        fun fromFrequency(mhz: Int): WifiChannel? = when {
            mhz == 2484 -> WifiChannel(14, false)
            mhz in 2412..2472 && (mhz - 2412) % 5 == 0 -> WifiChannel((mhz - 2407) / 5, false)
            mhz in 5160..5885 && mhz % 5 == 0 -> WifiChannel((mhz - 5000) / 5, true)
            else -> null
        }
    }
}

internal data class WifiChannelHistory(val last5Ghz: Int? = null, val last2Ghz: Int? = null) {
    fun observed(channel: WifiChannel?): WifiChannelHistory = when {
        channel == null -> this
        channel.is5Ghz -> copy(last5Ghz = channel.number)
        else -> copy(last2Ghz = channel.number)
    }
}

internal interface WifiChannelHistoryStore {
    fun load(): WifiChannelHistory
    fun save(history: WifiChannelHistory)
}

internal class RememberedWifiChannels(private val store: WifiChannelHistoryStore) {
    var history = store.load()
        private set

    fun select(supports5Ghz: Boolean?, current: WifiChannel?): P2pChannelSelection {
        val updated = history.observed(current)
        if (updated != history) { store.save(updated); history = updated }
        return P2pChannelPolicy.select(supports5Ghz, current, history)
    }
}

internal data class P2pChannelSelection(val target: Int, val currentWifi: Int?) {
    val candidates: List<Int> get() = listOfNotNull(target, currentWifi, 0).distinct()
}

internal object P2pChannelPolicy {
    fun select(supports5Ghz: Boolean?, current: WifiChannel?, history: WifiChannelHistory): P2pChannelSelection {
        val known5Ghz = history.last5Ghz?.takeIf { it in 32..177 }
        // Some TV drivers report false even while connected at 5GHz. Observed STA
        // history remains proof of support after switching to 2.4GHz or disconnecting.
        val target = if (supports5Ghz == true || current?.is5Ghz == true || known5Ghz != null) {
            current?.takeIf { it.is5Ghz }?.number ?: known5Ghz ?: 149
        } else {
            current?.takeUnless { it.is5Ghz }?.number ?: history.last2Ghz?.takeIf { it in 1..14 } ?: 11
        }
        return P2pChannelSelection(target, current?.number)
    }
}

/** Debounces Wi-Fi observations, and remembers degradation until the inputs change. */
internal class P2pChannelTracker {
    var latest: P2pChannelSelection? = null
        private set
    private var changedAt = 0L
    private var applied: P2pChannelSelection? = null
    private var appliedChannel: Int? = null

    fun observe(selection: P2pChannelSelection, now: Long) {
        if (latest != selection) {
            latest = selection
            changedAt = now
        }
    }

    fun pending(now: Long): Boolean = latest?.let {
        now - changedAt >= 1000 && it != applied && it.target != appliedChannel
    } ?: false

    fun applied(selection: P2pChannelSelection, channel: Int?) {
        applied = selection
        appliedChannel = channel
    }
}

/** A timed-out create must be reconciled by the platform, never followed by another create blindly. */
internal class UncertainP2pGroupException(cause: Throwable) : Exception("P2P group creation did not settle", cause)

internal data class StartedP2pGroup<G>(val group: G, val requestedChannel: Int?)

/** Only a settled failure may fall back to negotiation; a late create must never race discovery. */
internal suspend fun <G> startP2pReceiver(
    create: suspend () -> G,
    negotiate: suspend (Exception) -> Unit,
): G? = try {
    create()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (uncertain: UncertainP2pGroupException) {
    throw uncertain
} catch (failure: Exception) {
    negotiate(failure)
    null
}

internal suspend fun rebuildIdleP2pGroup(
    isIdle: suspend () -> Boolean,
    advertise: suspend (Boolean) -> Unit,
    available: Boolean,
    replace: suspend () -> Unit,
): Boolean {
    if (!isIdle()) return false
    advertise(false)
    if (!isIdle()) { advertise(available); return false }
    replace()
    advertise(available)
    return true
}

internal suspend fun <G> startP2pGroupWithFallback(
    selection: P2pChannelSelection,
    configure: suspend (Int) -> Boolean,
    create: suspend () -> G,
    rejected: (Int?, Exception) -> Unit,
): StartedP2pGroup<G> {
    var lastFailure: Exception? = null
    for (candidate in selection.candidates) {
        val controllable = try {
            configure(candidate)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            rejected(candidate, failure)
            lastFailure = failure
            continue
        }
        try {
            return StartedP2pGroup(create(), candidate.takeIf { controllable })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (uncertain: UncertainP2pGroupException) {
            throw uncertain
        } catch (failure: Exception) {
            rejected(candidate.takeIf { controllable }, failure)
            // There is no different setting to try if the API itself is unavailable.
            if (!controllable) throw failure
            lastFailure = failure
        }
    }
    throw requireNotNull(lastFailure)
}
