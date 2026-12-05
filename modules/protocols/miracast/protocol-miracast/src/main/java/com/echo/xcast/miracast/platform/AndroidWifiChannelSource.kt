package com.echo.xcast.miracast.platform

import android.content.Context
import android.net.wifi.SupplicantState
import android.net.wifi.WifiManager
import com.echo.xcast.common.LogSink

/** STA history only: neither P2P selections nor disconnected/stale frequency values are persisted. */
internal class AndroidWifiChannelSource(context: Context, private val log: LogSink) {
    private val wifi = context.getSystemService(WifiManager::class.java)
    private val preferences = context.getSharedPreferences("miracast_wifi_channels", Context.MODE_PRIVATE)
    private val memory = RememberedWifiChannels(object : WifiChannelHistoryStore {
        override fun load() = WifiChannelHistory(
            preferences.getInt("last_5ghz", 0).takeIf { it in 32..177 },
            preferences.getInt("last_2ghz", 0).takeIf { it in 1..14 },
        )
        override fun save(history: WifiChannelHistory) {
            preferences.edit().putInt("last_5ghz", history.last5Ghz ?: 0)
                .putInt("last_2ghz", history.last2Ghz ?: 0).apply()
        }
    })
    private var previousDiagnostic: String? = null

    @Suppress("DEPRECATION") // Still supported; this receiver never requests a secondary STA network.
    fun read(): P2pChannelSelection {
        val supports5Ghz = runCatching { wifi?.is5GHzBandSupported }.getOrNull()
        val info = runCatching { if (wifi?.isWifiEnabled == true) wifi.connectionInfo else null }.getOrNull()
        val current = info?.takeIf { it.supplicantState == SupplicantState.COMPLETED }
            ?.let { WifiChannel.fromFrequency(it.frequency) }
        val selection = memory.select(supports5Ghz, current)
        val diagnostic = "Wi-Fi supports5GHz=$supports5Ghz frequency=${info?.frequency} connected=${current != null} " +
            "history=${memory.history} target=${selection.target} current=${selection.currentWifi}"
        if (previousDiagnostic != diagnostic) {
            log.write("XCastMiracast", diagnostic, null)
            previousDiagnostic = diagnostic
        }
        return selection
    }
}
