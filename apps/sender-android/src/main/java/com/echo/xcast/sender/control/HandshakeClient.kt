package com.echo.xcast.sender.control

import com.echo.xcast.common.android.AndroidLogSink

import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.sender.discovery.ManualEndpoint
import com.echo.xcast.sender.encode.SenderCodecCapabilities
import com.echo.xcast.wire.ANDROID_SYSTEM_INPUT
import com.echo.xcast.wire.ControlIdleTimeout
import com.echo.xcast.wire.FecState
import com.echo.xcast.wire.MediaCapabilities
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.MediaReady
import com.echo.xcast.wire.ReceiverHello
import com.echo.xcast.wire.adaptive.TransportBudgetRequest

import com.echo.xcast.wire.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.*

/** One explicit connection, never falls back to cellular/default routing or auto-reconnects. */
internal class HandshakeClient(private val input: com.echo.xcast.sender.capture.ProjectionInput? = null) {
    private var inputHello: ReceiverHello? = null
    private var inputLan: LanConnection? = null
    private var inputHost: String? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var negotiation: NegotiationClient? = null

    suspend fun connect(lan: LanConnection, endpoint: ManualEndpoint, expectedId: String?,
        senderId: String, senderName: String, media: MediaCapabilities = SenderCodecCapabilities.query(),
        connected: suspend (ReceiverHello, MediaCapabilities) -> Unit) = withContext(Dispatchers.IO) {
        val address = InetAddress.getByName(endpoint.address)
        require(lan.contains(address)) { "Receiver is outside the selected LAN" }
        val active = Socket()
        socket = active
        try {
            ensureActive()
            lan.bindSocket(active, address)
            active.tcpNoDelay = true
            active.connect(InetSocketAddress(address, endpoint.port), 5_000)
            coroutineScope {
                val client = NegotiationClient(active, this, remoteInput = input != null, controlState = {
                    AndroidLogSink.i("XCastControl", "state=$it idleWindowMs=${ControlIdleTimeout.WINDOW_MS}")
                })
                negotiation = client
                client.run(senderId, senderName, media, expectedId) { hello ->
                    inputHello = hello; inputLan = lan; inputHost = endpoint.address
                    connected(hello, media)
                }
            }
        } finally {
            active.close()
            negotiation = null
            if (socket === active) socket = null
        }
    }

    suspend fun stop() { try { negotiation?.stop() } finally { close() } }
    suspend fun configure(config: MediaConfig): MediaReady = checkNotNull(negotiation).configure(config)
    suspend fun start() {
        val active = checkNotNull(negotiation)
        active.start()
        val hello = inputHello ?: return
        if (ANDROID_SYSTEM_INPUT in hello.features) {
            input?.connect(hello.sessionId, requireNotNull(inputHost), requireNotNull(inputLan), active::openInput)
        }
    }
    suspend fun updateTracks(config: MediaConfig): MediaReady = checkNotNull(negotiation).updateTracks(config)
    suspend fun fecState(state: FecState): Boolean = checkNotNull(negotiation).fecState(state)
    suspend fun transportBudget(budget: TransportBudgetRequest): Boolean = checkNotNull(negotiation).transportBudget(budget)

    fun close() { runCatching { input?.close() }; runCatching { socket?.close() }; socket = null }
}
