package com.echo.xcast.receiver.control

import com.echo.xcast.wire.InputCapabilities
import com.echo.xcast.wire.InputEvent
import com.echo.xcast.wire.InputGeometry
import com.echo.xcast.wire.InputPoint
import com.echo.xcast.wire.obj
import com.echo.xcast.wire.string

import com.echo.xcast.api.*
import com.echo.xcast.input.*
import com.echo.xcast.wire.*
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

/** Target routing is based on the published owner, never on whichever tile currently has focus. */
internal class XCastRemoteInput(private val identity: () -> InputIdentity) : RemoteInputPort {
    private val connections = ConcurrentHashMap<String, ReceiverInputSession>()
    @Volatile private var snapshot = CastSnapshot()
    private val changes = MutableStateFlow(0L)
    @Synchronized private fun changed() { changes.value++ }
    fun create(id: String, address: String, scope: CoroutineScope): ReceiverInputSession =
        ReceiverInputSession(identity, scope, id, address, ::changed) { connections.remove(id); changed() }
            .also { connections[id] = it }
    fun bind(id: String, source: SourceId?) { connections[id]?.source = source; changed() }
    override fun observeAvailability(target: ControlTarget): Flow<Boolean> = changes.map { available(target) }.distinctUntilChanged()
    fun remove(id: String) { connections.remove(id)?.close() }
    fun publish(value: CastSnapshot) {
        snapshot = value
        changed()
        connections.values.forEach { it.validate() }
    }
    private fun session(target: ControlTarget): ReceiverInputSession? {
        val source = snapshot.sessions[target.sessionId]?.takeIf {
            it.protocol == ProtocolId("xcast") && it.mediaVersion == target.mediaVersion && it.playback != PlaybackState.ERROR
        }?.source ?: return null
        return connections.values.singleOrNull { it.source == source && it.available }
    }
    override fun available(target: ControlTarget) = session(target) != null
    override fun open(target: ControlTarget): RemoteInputLease? = null
    override fun request(target: ControlTarget): RemoteInputRequest {
        val selected = session(target) ?: return super.request(target)
        return selected.request { session(target) === selected }
    }
}

internal class ReceiverInputSession(private val identityFactory: () -> InputIdentity, private val ownerScope: CoroutineScope,
    private val id: String, private val address: String, private val changed: () -> Unit, private val onClose: () -> Unit) : ReceiverInputControl {
    @Volatile var source: SourceId? = null
    @Volatile private var streaming = false
    @Volatile private var closed = false
    @Volatile private var listener: SSLServerSocket? = null
    @Volatile private var peerAddress: java.net.InetAddress? = null
    @Volatile private var connection: SecureInputConnection? = null
    private var job: Job? = null
    private val requested = MutableStateFlow<Request?>(null)
    @Volatile private var capabilities: InputCapabilities? = null
    @Volatile private var geometry: InputGeometry? = null
    val available get() = !closed && streaming && listener != null
    val port get() = listener?.localPort ?: 0
    override suspend fun open(peer: InetSocketAddress): Int = withContext(Dispatchers.IO) {
        check(!closed)
        peerAddress = peer.address
        if (listener == null) {
            val identity = identityFactory()
            ensureActive()
            check(!closed)
            val server = identity.context().serverSocketFactory.createServerSocket() as SSLServerSocket
            server.needClientAuth = true
            server.enabledProtocols = server.supportedProtocols.filter { it in setOf("TLSv1.2", "TLSv1.3") }.toTypedArray()
            synchronized(this@ReceiverInputSession) {
                if (closed) { server.close(); error("Input session closed") }
                try { server.bind(InetSocketAddress(address, 0), 1); server.soTimeout = 250 }
                catch (failure: Exception) { server.close(); throw failure }
                listener = server
                streaming = true
            }
            changed()
            job = ownerScope.launch(Dispatchers.IO) {
                try {
                    while (isActive && !closed) {
                        val socket = try { server.accept() as SSLSocket } catch (_: SocketTimeoutException) { continue }
                        if (socket.inetAddress != peerAddress || connection != null) { socket.close(); continue }
                        val active = SecureInputConnection(socket, identity, id)
                        connection = active
                        try {
                            active.run(confirm = { peer ->
                                if (peer.known) true else requested.filterNotNull().first().confirm(peer)
                            }, ready = {}, receive = { message ->
                                when (message.type) {
                                    "CAPS" -> {
                                        capabilities = InputCapabilities.parse(message.body.obj("capabilities"))
                                        val next = InputGeometry.parse(message.body.obj("geometry"))
                                        if (geometry != null && geometry != next) requested.value?.close()
                                        geometry = next
                                        requested.value?.begin()
                                    }
                                    "GRANT" -> requested.value?.grant(message.body.string("lease", 128))
                                    "RELEASE" -> requested.value?.release(message.body.string("lease", 128))
                                    else -> error("Unexpected input message")
                                }
                            })
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { /* Only this optional input channel fails. */ }
                        finally { active.close(); connection = null; requested.value?.close(); capabilities = null; geometry = null }
                        // The source does not reconnect automatically after an input failure.
                        close()
                    }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Input listener failure cannot cancel media. */ }
                finally { close(); runCatching { server.close() } }
            }
        }
        port
    }
    override fun invalidate() { requested.value?.close() }
    fun validate() { requested.value?.let { if (!it.current()) it.close() } }
    fun request(current: () -> Boolean): RemoteInputRequest {
        requested.value?.close()
        return Request(current).also { requested.value = it; it.begin() }
    }
    private inner class Request(val current: () -> Boolean) : RemoteInputRequest, RemoteInputLease {
        private val token = UUID.randomUUID().toString()
        private val status = MutableStateFlow(RemoteInputStatus(RemoteInputPhase.WAITING, "等待发送端授权"))
        private val approval = CompletableDeferred<Boolean>()
        private var sent = false
        private var retired = false
        private var geometryRevision = 0L
        override val state = status.asStateFlow()
        override val lease: RemoteInputLease? get() = this.takeIf { valid }
        override val valid get() = !retired && state.value.phase == RemoteInputPhase.ACTIVE && current() && available && connection?.active == true
        override val capabilities get() = this@ReceiverInputSession.capabilities?.let {
            RemoteInputCapabilities(it.mode, it.maxContacts, it.keyboard, it.mouse, it.actions)
        } ?: RemoteInputCapabilities()
        suspend fun confirm(peer: InputPeer): Boolean {
            if (retired || !current()) return false
            if (peer.known) return true
            status.value = RemoteInputStatus(RemoteInputPhase.PAIRING, "请与发送端核对双方指纹", peer.localFingerprint, peer.remoteFingerprint)
            return approval.await() && !retired && current()
        }
        override fun confirmPairing(accepted: Boolean) {
            approval.complete(accepted)
            if (accepted) status.value = RemoteInputStatus(RemoteInputPhase.WAITING, "等待发送端确认") else close()
        }
        fun begin() {
            if (retired || sent || !current() || !available || connection?.active != true || geometry == null || this@ReceiverInputSession.capabilities == null) return
            geometryRevision = requireNotNull(geometry).revision
            sent = connection?.offer("REQUEST", buildJsonObject { put("lease", token); put("geometry", geometryRevision) }) == true
        }
        fun grant(value: String) {
            if (!retired && sent && value == token && current()) status.value = RemoteInputStatus(RemoteInputPhase.ACTIVE)
        }
        fun release(value: String) { if (value == token) close() }
        override fun send(event: RemoteInput): Boolean {
            if (!valid || geometry?.revision != geometryRevision) { close(); return false }
            val encoded = when (event) {
                is RemoteInput.Action -> InputEvent("action", event.name)
                is RemoteInput.Touch -> InputEvent("touch", event.action, event.contacts.map { InputPoint(it.id, it.x, it.y) }, event.changedId)
                else -> return false
            }
            return connection?.offer("EVENT", buildJsonObject {
                put("lease", token); put("geometry", geometryRevision); put("event", encoded.json())
            }) == true
        }
        override fun close() {
            if (retired) return
            retired = true; approval.complete(false)
            connection?.offer("RELEASE", buildJsonObject { put("lease", token) })
            status.value = RemoteInputStatus(RemoteInputPhase.CLOSED)
            if (requested.value === this) requested.value = null
        }
    }
    @Synchronized override fun close() {
        if (closed) return
        closed = true; streaming = false; onClose()
        requested.value?.close(); connection?.close(); runCatching { listener?.close() }; job?.cancel()
    }
}
