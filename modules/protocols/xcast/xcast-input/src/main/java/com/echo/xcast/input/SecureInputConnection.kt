package com.echo.xcast.input

import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.WireCodec

import com.echo.xcast.wire.*
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

data class InputPeer(val localFingerprint: String, val remoteFingerprint: String, val known: Boolean)

/** A separate, bounded TLS stream. No input is delivered before BOTH pairing decisions. */
class SecureInputConnection(private val socket: SSLSocket, private val identity: TlsInputIdentity,
    private val session: String) : AutoCloseable {
    private val closed = AtomicBoolean()
    private val queue = InputMessageQueue()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var authenticated = false
    @Volatile private var receivedAt = now()
    @Volatile private var writingAt = 0L
    private var serial = 0L
    val active get() = authenticated && !closed.get()
    fun offer(type: String, body: JsonObject = buildJsonObject {}): Boolean {
        if (!active) return false
        if (!queue.offer(type, body)) { close(); return false }
        wake.trySend(Unit)
        return true
    }
    suspend fun run(confirm: suspend (InputPeer) -> Boolean, ready: suspend () -> Unit,
        receive: suspend (ControlMessage) -> Unit) = withContext(Dispatchers.IO) {
        try {
            socket.tcpNoDelay = true
            socket.enabledProtocols = socket.supportedProtocols.filter { it in setOf("TLSv1.2", "TLSv1.3") }.toTypedArray()
            socket.soTimeout = 5000
            socket.startHandshake()
            val peer = java.security.MessageDigest.getInstance("SHA-256").digest((socket.session.peerCertificates.single() as X509Certificate).publicKey.encoded).joinToString("") { "%02X".format(it.toInt() and 255) }
            fun write(type: String, body: JsonObject = buildJsonObject {}) {
                writingAt = now()
                try { WireCodec.write(socket.outputStream, ControlMessage(type, ++serial, session, body)) }
                finally { writingAt = 0 }
            }
            var lastId = 0L
            fun read(): ControlMessage {
                val message = requireNotNull(WireCodec.read(socket.inputStream))
                require(message.version == 1 && message.sessionId == session && message.id > lastId)
                require(message.body.toString().toByteArray(Charsets.UTF_8).size <= 8192)
                lastId = message.id
                return message
            }
            write("BIND")
            require(read().type == "BIND")
            // Pairing may await the user, but never indefinitely or after lifecycle cancellation.
            socket.soTimeout = 120000
            val accepted = withTimeout(120000) { confirm(InputPeer(identity.fingerprint, peer, identity.trusted(peer))) }
            if (!accepted) return@withContext
            write("TRUST")
            require(read().type == "TRUST")
            identity.trust(peer)
            authenticated = true
            receivedAt = now()
            socket.soTimeout = 1000
            coroutineScope {
                val writer = launch {
                    while (isActive && active) {
                        withTimeoutOrNull(250) { wake.receive() }
                        while (true) {
                            val next = queue.poll() ?: break
                            write(next.first, next.second)
                        }
                        write("PING")
                    }
                }
                val watchdog = launch {
                    while (isActive && active) {
                        delay(100)
                        val time = now()
                        if (time - receivedAt >= 1000 || writingAt != 0L && time - writingAt >= 1000) close()
                    }
                }
                try {
                    ready()
                    while (isActive && active) {
                        val message = read()
                        if (message.type != "PING") receive(message)
                        receivedAt = now()
                    }
                } finally { writer.cancel(); watchdog.cancel(); close() }
            }
        } finally { close() }
    }
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            authenticated = false
            runCatching { socket.close() }
            queue.clear()
            wake.close()
        }
    }
    private fun now() = System.nanoTime() / 1000000
}
