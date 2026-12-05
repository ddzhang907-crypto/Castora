package com.echo.xcast.miracast.platform

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.content.Context
import android.content.pm.PackageManager
import android.net.MacAddress
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Handler
import android.os.Looper
import com.echo.xcast.common.LogSink
import java.lang.reflect.Method

/** Updates the incoming request, then preserves the firmware's confirmation/PIN flow. API 33+ only. */
@TargetApi(33)
@SuppressLint("MissingPermission")
internal class AndroidP2pGoIntent private constructor(
    private val manager: WifiP2pManager,
    private val channel: WifiP2pManager.Channel,
    private val setter: Method,
    private val log: LogSink,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var closed = false
    private var registered = false
    private var awaitingConnection = false
    private var timeout: Runnable? = null
    private val requests = P2pGoIntentRequest { address ->
        clearTimeout()
        handoff(MacAddress.fromString(address), WifiP2pManager.CONNECTION_REQUEST_DEFER_TO_SERVICE)
    }

    fun ensureRegistered() {
        if (closed || registered || awaitingConnection) return
        registered = true
        try {
            manager.addExternalApprover(channel, ALL_PEERS, object : WifiP2pManager.ExternalApproverRequestListener {
                override fun onAttached(address: MacAddress) {
                    if (!closed) log.write(TAG, "Incoming GO intent override attached: intent=${P2pGoIntentRequest.GROUP_OWNER_INTENT}", null)
                }
                override fun onDetached(address: MacAddress, reason: Int) {
                    registered = false
                    if (!closed) log.write(TAG, "GO intent approver detached: reason=$reason", null)
                }
                override fun onConnectionRequested(requestType: Int, config: WifiP2pConfig, device: WifiP2pDevice) {
                    if (closed) return
                    awaitingConnection = true
                    clearTimeout()
                    val request = requests.begin(config.deviceAddress)
                    if (requestType != WifiP2pManager.ExternalApproverRequestListener.REQUEST_TYPE_NEGOTIATION) {
                        requests.finish(request)
                        return
                    }
                    timeout = Runnable {
                        if (!closed && requests.finish(request)) log.write(TAG, "GO intent update timed out; using system negotiation", null)
                    }.also { handler.postDelayed(it, 2000) }
                    val updated = WifiP2pConfig(config).apply { groupOwnerIntent = P2pGoIntentRequest.GROUP_OWNER_INTENT }
                    try {
                        setter.invoke(manager, channel, updated, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {
                                if (!closed && requests.finish(request)) log.write(TAG, "Incoming GO intent set to ${updated.groupOwnerIntent}", null)
                            }
                            override fun onFailure(reason: Int) {
                                if (!closed && requests.finish(request)) log.write(TAG, "GO intent update failed: reason=$reason; using system negotiation", null)
                            }
                        })
                    } catch (failure: Exception) {
                        log.write(TAG, "GO intent update unavailable; using system negotiation", failure)
                        requests.finish(request)
                    }
                }
                override fun onPinGenerated(address: MacAddress, pin: String) {
                    if (!closed) handoff(address, WifiP2pManager.CONNECTION_REQUEST_DEFER_SHOW_PIN_TO_SERVICE)
                }
            })
        } catch (failure: Exception) {
            registered = false
            log.write(TAG, "GO intent approver unavailable; using system negotiation", failure)
        }
    }

    fun connectionFinished() {
        requests.invalidate()
        clearTimeout()
        awaitingConnection = false
    }

    private fun handoff(peer: MacAddress, result: Int) {
        if (closed) return
        try {
            manager.setConnectionRequestResult(channel, peer, result, object : WifiP2pManager.ActionListener {
                override fun onSuccess() = Unit
                override fun onFailure(reason: Int) { log.write(TAG, "P2P approval handoff failed: reason=$reason", null) }
            })
        } catch (failure: Exception) { log.write(TAG, "P2P approval handoff unavailable", failure) }
    }

    fun close() {
        closed = true
        clearTimeout()
        if (requests.pending) runCatching { manager.cancelConnect(channel, null) }
        requests.invalidate()
        if (registered) runCatching { manager.removeExternalApprover(channel, ALL_PEERS, null) }
        registered = false
    }

    private fun clearTimeout() { timeout?.let(handler::removeCallbacks); timeout = null }

    companion object {
        private const val TAG = "XCastMiracast"
        private val ALL_PEERS = MacAddress.fromString("ff:ff:ff:ff:ff:ff")

        fun create(context: Context, manager: WifiP2pManager, channel: WifiP2pManager.Channel, log: LogSink): AndroidP2pGoIntent? {
            if (listOf("android.permission.NETWORK_STACK", "android.permission.MANAGE_WIFI_NETWORK_SELECTION").any {
                    context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
                }) {
                log.write(TAG, "GO intent override lacks system permissions; using system negotiation", null)
                return null
            }
            return try {
                val setter = manager.javaClass.getMethod("setOngoingPeerConfig", WifiP2pManager.Channel::class.java,
                    WifiP2pConfig::class.java, WifiP2pManager.ActionListener::class.java)
                AndroidP2pGoIntent(manager, channel, setter, log)
            } catch (failure: Exception) {
                log.write(TAG, "GO intent override API unavailable; using system negotiation", failure)
                null
            }
        }
    }
}
