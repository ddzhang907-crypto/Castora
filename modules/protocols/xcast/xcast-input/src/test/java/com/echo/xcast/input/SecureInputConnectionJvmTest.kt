package com.echo.xcast.input

import com.echo.xcast.wire.ControlMessage
import com.echo.xcast.wire.string

import com.echo.xcast.wire.*
import java.io.File
import java.net.InetAddress
import java.util.UUID
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SecureInputConnectionJvmTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun identity(): TlsInputIdentity {
        val password = UUID.randomUUID().toString()
        val keystore = File(temporary.root, "input-test.p12")
        val bin = File(System.getProperty("java.home"), "bin")
        val keytool = File(bin, "keytool").takeIf { it.isFile } ?: File(bin, "keytool.exe")
        val generate = ProcessBuilder(
            keytool.absolutePath, "-genkeypair", "-alias", "input-test", "-keyalg", "EC",
            "-groupname", "secp256r1", "-dname", "CN=localhost", "-validity", "2", "-noprompt",
            "-storetype", "PKCS12", "-keystore", keystore.absolutePath, "-storepass", password,
        ).redirectErrorStream(true).start()
        val diagnostic = generate.inputStream.bufferedReader().use { it.readText() }
        check(generate.waitFor() == 0) { "Could not generate the test identity: $diagnostic" }
        val store = java.security.KeyStore.getInstance("PKCS12").apply {
            keystore.inputStream().use { load(it, password.toCharArray()) }
        }
        val keys = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(store, password.toCharArray())
        }
        val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
        val ssl = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, java.security.SecureRandom()) }
        return object : TlsInputIdentity {
            override val fingerprint = java.security.MessageDigest.getInstance("SHA-256").digest(store.getCertificate("input-test").publicKey.encoded).joinToString("") { "%02X".format(it.toInt() and 255) }
            override fun trusted(peer: String) = false
            override fun trust(peer: String) { assertEquals(fingerprint, peer) }
            override fun context() = ssl
        }
    }
    private fun listener(identity: TlsInputIdentity, port: Int = 0) =
        (identity.context().serverSocketFactory.createServerSocket(port, 1, InetAddress.getByName("127.0.0.1")) as SSLServerSocket).apply {
            needClientAuth = true
        }

    @Test fun bothPairingDecisionsAreRequiredAndHeartbeatSurvivesIdle() = runBlocking {
        val identity = identity()
        listener(identity).use { server ->
            val serverApproved = CompletableDeferred<Boolean>()
            val clientApproved = CompletableDeferred<Boolean>()
            val serverPeer = CompletableDeferred<InputPeer>()
            val clientPeer = CompletableDeferred<InputPeer>()
            val serverChannel = CompletableDeferred<SecureInputConnection>()
            val serverReady = CompletableDeferred<Unit>()
            val clientReady = CompletableDeferred<Unit>()
            val event = CompletableDeferred<ControlMessage>()
            val serverJob = launch(Dispatchers.IO) {
                val channel = SecureInputConnection(server.accept() as SSLSocket, identity, "test-session")
                serverChannel.complete(channel)
                runCatching { channel.run({ peer -> serverPeer.complete(peer); serverApproved.await() },
                    { serverReady.complete(Unit) }, { event.complete(it) }) }.onFailure {
                    serverPeer.completeExceptionally(it); serverReady.completeExceptionally(it)
                }
            }
            val client = SecureInputConnection(identity.context().socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket,
                identity, "test-session")
            val clientJob = launch(Dispatchers.IO) {
                runCatching { client.run({ peer -> clientPeer.complete(peer); clientApproved.await() }, { clientReady.complete(Unit) }, {}) }.onFailure {
                    clientPeer.completeExceptionally(it); clientReady.completeExceptionally(it)
                }
            }
            try {
                withTimeout(10000) { serverPeer.await(); clientPeer.await() }
                assertEquals(64, clientPeer.await().remoteFingerprint.length)
                assertFalse(client.offer("EVENT"))
                serverApproved.complete(true)
                delay(150)
                assertFalse(serverReady.isCompleted)
                assertFalse(clientReady.isCompleted)
                clientApproved.complete(true)
                withTimeout(5000) { serverReady.await(); clientReady.await() }
                delay(1500) // Input heartbeats, independent of the media connection.
                assertTrue(client.active)
                assertTrue(serverChannel.await().active)
                assertTrue(client.offer("EVENT", buildJsonObject { put("proof", "after-both-decisions") }))
                assertEquals("after-both-decisions", withTimeout(2000) { event.await() }.body.string("proof"))
                serverChannel.await().close()
                withTimeout(2000) { clientJob.join() }
                assertFalse(client.active)
            } finally { client.close(); serverChannel.await().close(); clientJob.cancelAndJoin(); serverJob.cancelAndJoin() }
        }
    }

    @Test fun aDifferentMediaSessionIsRejectedBeforePairing() = runBlocking {
        val identity = identity()
        listener(identity).use { server ->
            var approved = false
            val serving = launch(Dispatchers.IO) {
                val channel = SecureInputConnection(server.accept() as SSLSocket, identity, "expected")
                runCatching { channel.run({ approved = true; true }, {}, {}) }
            }
            val client = SecureInputConnection(identity.context().socketFactory.createSocket("127.0.0.1", server.localPort) as SSLSocket, identity, "other")
            try {
                val failure = withTimeout(5000) {
                    val result = runCatching { client.run({ approved = true; true }, {}, {}) }
                    serving.join(); result.exceptionOrNull()
                }
                assertTrue("A media binding mismatch must follow successful TLS: $failure", failure is IllegalArgumentException)
                assertFalse(approved)
                assertFalse(client.active)
            } finally { client.close(); serving.cancelAndJoin() }
        }
    }
}
