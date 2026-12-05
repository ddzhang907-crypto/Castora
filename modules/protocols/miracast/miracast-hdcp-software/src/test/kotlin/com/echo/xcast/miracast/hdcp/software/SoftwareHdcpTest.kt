package com.echo.xcast.miracast.hdcp.software

import com.echo.xcast.miracast.hdcp.*
import com.echo.xcast.miracast.wire.HdcpMessages as M
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPrivateCrtKey
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SoftwareHdcpTest {
    private val ip = InetAddress.getByName("127.0.0.1")
    private fun waitFor(predicate: () -> Boolean) {
        val end = System.nanoTime() + 3_000_000_000
        while (!predicate()) { check(System.nanoTime() < end) { "Timed out" }; Thread.sleep(5) }
    }
    @Test fun independentAesAndHmacKnownAnswers() {
        HdcpCrypto.selfTest()
        assertArrayEquals(HdcpCrypto.hex("58e2fccefa7e3061367f1d57a4e7455a"),
            HdcpCrypto.dkey(ByteArray(16), ByteArray(8), ByteArray(8), 1))
        assertArrayEquals(HdcpCrypto.hex("874d6191b620e3261bef6864990db6ce"), HdcpCrypto.crypt(
            HdcpCrypto.hex("2b7e151628aed2a6abf7158809cf4f3c"), HdcpCrypto.hex("f0f1f2f3f4f5f6f7"), 0,
            java.lang.Long.parseUnsignedLong("f8f9fafbfcfdfeff", 16), HdcpCrypto.hex("6bc1bee22e409f96e93d7e117393172a")))
    }
    @Test fun encryptedIdentityValidatesCrtAndCertificate() {
        val loaded = ReceiverIdentity.load(fixture.encrypted, fixture.wrapping, fixture.root)
        assertArrayEquals(fixture.identity.certificate, loaded.certificate)
        assertEquals(16, loaded.kh.size)
        assertTrue(runCatching { ReceiverIdentity.load(fixture.encrypted.copyOf().apply { this[80] = (this[80].toInt() xor 1).toByte() }, fixture.wrapping, fixture.root) }.isFailure)
        assertTrue(runCatching { ReceiverIdentity.load(fixture.encrypted, ByteArray(16), fixture.root) }.isFailure)
    }
    @Test fun realAuthenticationPairingAndIndependentStreamCounters() {
        val provider = fixture.provider()
        repeat(2) { // second connection uses Stored Km and fresh rrx/Ks/riv
            val rx = provider.receiver(ip, ip)
            val tx = provider.transmitter(ip, ip)
            try {
                assertFalse(tx.status.ready)
                assertTrue(runCatching { tx.encrypt(0, byteArrayOf(1)) }.isFailure)
                tx.authenticate(rx.port)
                waitFor { rx.status.ready }
                var expected = 0L
                for (size in listOf(1, 15, 16, 17, 188, 4097)) {
                    val plain = ByteArray(size) { (it * 13).toByte() }
                    val cipher = tx.encrypt(0, plain)
                    assertEquals(expected, cipher.inputCounter)
                    assertEquals(size, cipher.bytes.size)
                    // A one-byte ciphertext equals its plaintext with probability 1/256.
                    if (size >= 16) assertFalse(plain.contentEquals(cipher.bytes))
                    assertArrayEquals(plain, rx.decrypt(cipher.streamCounter, cipher.inputCounter, cipher.bytes, rx.status.keyEpoch))
                    assertTrue(runCatching { rx.decrypt(cipher.streamCounter, cipher.inputCounter, cipher.bytes, rx.status.keyEpoch) }.isFailure)
                    expected += (size + 15) / 16
                }
                val audio = tx.encrypt(1, ByteArray(40))
                assertEquals(1, audio.streamCounter); assertEquals(0L, audio.inputCounter)
                assertArrayEquals(ByteArray(40), rx.decrypt(audio.streamCounter, 0, audio.bytes, rx.status.keyEpoch))
                assertTrue(runCatching { rx.decrypt(0, expected, ByteArray(16), rx.status.keyEpoch - 1) }.isFailure)
            } finally { tx.close(); rx.close(); tx.close(); rx.close() }
            assertEquals(HdcpState.CLOSED, rx.status.state)
        }
    }
    @Test fun signedRevocationsAndRollbackAreEnforced() {
        val provider = fixture.provider()
        assertTrue(runCatching { provider.updateRevocations(fixture.srm) }.isFailure)
        assertTrue(runCatching { provider.updateRevocations(fixture.srm.copyOf().apply { this[lastIndex]++ }) }.isFailure)
        val revoked = fixture.srm(2, listOf(fixture.identity.certificate.copyOfRange(0, 5)))
        provider.updateRevocations(revoked)
        val rx = provider.receiver(ip, ip); val tx = provider.transmitter(ip, ip)
        try { assertTrue(runCatching { tx.authenticate(rx.port) }.isFailure) }
        finally { tx.close(); rx.close() }
    }
    @Test fun receiverRejectsOutOfOrderSkeAndCloseReleasesListeningSocket() {
        val rx = fixture.provider().receiver(ip, ip)
        Socket(ip, rx.port).use { connection ->
            connection.getOutputStream().write(M.message(M.SKE, ByteArray(24)))
            waitFor { rx.status.state == HdcpState.FAILED }
        }
        rx.close()
        ServerSocket(rx.port, 1, ip).close()
    }
    @Test fun revocationStopsAnAlreadyAuthenticatedTransmitter() {
        val provider = fixture.provider(); val rx = provider.receiver(ip, ip); val tx = provider.transmitter(ip, ip)
        try {
            tx.authenticate(rx.port)
            provider.updateRevocations(fixture.srm(2, listOf(fixture.identity.certificate.copyOfRange(0, 5))))
            assertTrue(runCatching { tx.encrypt(0, byteArrayOf(1)) }.isFailure)
            assertEquals(HdcpState.FAILED, tx.status.state)
        } finally { tx.close(); rx.close() }
    }
    @Test fun incompleteControlFrameCannotKeepAnAuthenticatedSessionAlive() {
        ServerSocket(0, 1, ip).use { server ->
            Socket(ip, server.localPort).use { sender -> server.accept().use { receiver ->
                sender.getOutputStream().write(byteArrayOf(M.AUTH_STATUS.toByte(), 0))
                val channel = HdcpChannel(receiver)
                val start = System.nanoTime()
                val failure = runCatching { channel.read(start + 3_000_000_000L) }.exceptionOrNull()
                assertTrue(failure is HdcpException)
                assertTrue(System.nanoTime() - start < 2_000_000_000L)
            } }
        }
    }
    @Test fun localityRetrySkeDelayAndLiveReauthenticationUseFreshEpochs() {
        val provider = fixture.provider(); val tx = provider.transmitter(ip, ip)
        val first = CompletableFuture<PeerKeys>(); val second = CompletableFuture<PeerKeys>()
        val renew = CompletableFuture<Unit>(); val stop = CompletableFuture<Unit>()
        ServerSocket(0, 1, ip).use { server ->
            val peer = CompletableFuture.runAsync {
                server.accept().use { socket ->
                    val channel = HdcpChannel(socket)
                    first.complete(peerHandshake(channel, delayFirstLocality = true))
                    renew.get(5, TimeUnit.SECONDS)
                    channel.send(M.AUTH_STATUS, byteArrayOf(0, 4, 1))
                    second.complete(peerHandshake(channel))
                    stop.get(5, TimeUnit.SECONDS)
                }
            }
            try {
                tx.authenticate(server.localPort)
                val keys = first.get(1, TimeUnit.SECONDS)
                // The receiving thread timestamps after the network delivery; allow its scheduling skew.
                assertTrue("SKE must precede TX enable by 200 ms", System.nanoTime() - keys.at >= 190_000_000L)
                val payload = ByteArray(4097) { it.toByte() }
                val old = tx.encrypt(0, payload)
                assertArrayEquals(payload, HdcpCrypto.crypt(keys.key, keys.iv, old.streamCounter, old.inputCounter, old.bytes))
                renew.complete(Unit)
                waitFor { tx.status.state == HdcpState.RENEWING }
                assertTrue(runCatching { tx.encrypt(0, payload) }.isFailure)
                waitFor { tx.status.ready && tx.status.keyEpoch == 2L }
                val fresh = tx.encrypt(0, payload); val newKeys = second.get(1, TimeUnit.SECONDS)
                assertEquals(0L, fresh.inputCounter)
                assertFalse(old.bytes.contentEquals(fresh.bytes))
                assertArrayEquals(payload, HdcpCrypto.crypt(newKeys.key, newKeys.iv, fresh.streamCounter, fresh.inputCounter, fresh.bytes))
            } finally { stop.complete(Unit); renew.complete(Unit); tx.close(); peer.get(5, TimeUnit.SECONDS) }
        }
    }
    @Test fun badHPrimeFailsWithoutEnablingEncryption() {
        val tx = fixture.provider().transmitter(ip, ip)
        ServerSocket(0, 1, ip).use { server ->
            val peer = CompletableFuture.runAsync { server.accept().use { peerHandshake(HdcpChannel(it), badH = true) } }
            try {
                assertTrue(runCatching { tx.authenticate(server.localPort) }.isFailure)
                assertFalse(tx.status.ready)
                assertTrue(runCatching { tx.encrypt(0, byteArrayOf(1)) }.isFailure)
            } finally { tx.close(); peer.get(5, TimeUnit.SECONDS) }
        }
    }
    @Test fun receiverReauthenticatesOnTheSameSocketAndRejectsOldEpochs() {
        val rx = fixture.provider().receiver(ip, ip)
        try { Socket(ip, rx.port).use { socket ->
            val channel = HdcpChannel(socket); var previousRrx = byteArrayOf()
            repeat(2) { iteration ->
                val deadline = System.nanoTime() + 3_000_000_000L
                val rtx = HdcpCrypto.random(8); val km = HdcpCrypto.random(16); val rn = HdcpCrypto.random(8)
                channel.send(M.AKE_INIT, rtx); channel.info(M.TX_INFO)
                channel.expect(M.CERT, deadline); channel.expect(M.RX_INFO, deadline)
                if (iteration > 0) {
                    assertEquals(HdcpState.RENEWING, rx.status.state)
                    assertTrue(runCatching { rx.decrypt(0, 0, ByteArray(16), iteration.toLong()) }.isFailure)
                }
                channel.send(M.NO_STORED_KM, HdcpCrypto.oaep(fixture.receiverPublic, km, false))
                val rrx = channel.expect(M.RRX, deadline).body
                assertFalse(previousRrx.contentEquals(rrx)); previousRrx = rrx
                val kd = HdcpCrypto.kd(km, rtx, rrx)
                assertArrayEquals(HdcpCrypto.h(kd, rtx, byteArrayOf(2, 0, 0), byteArrayOf(2, 0, 0), 1), channel.expect(M.H_PRIME, deadline).body)
                channel.expect(M.PAIRING, deadline)
                channel.send(M.LC_INIT, rn)
                assertArrayEquals(HdcpCrypto.l(kd, rrx, rn), channel.expect(M.L_PRIME, deadline).body)
                val ks = HdcpCrypto.random(16); val iv = HdcpCrypto.random(8)
                channel.send(M.SKE, HdcpCrypto.xor(ks, HdcpCrypto.xor(HdcpCrypto.dkey(km, rtx, rrx, 2, rn), ByteArray(8) + rrx)) + iv)
                waitFor { rx.status.ready && rx.status.keyEpoch == iteration + 1L }
                val plain = ByteArray(17) { it.toByte() }
                val bytes = HdcpCrypto.crypt(HdcpCrypto.xor(ks, ByteArray(16) { (it * 7).toByte() }), iv, 0, 0, plain)
                assertArrayEquals(plain, rx.decrypt(0, 0, bytes, rx.status.keyEpoch))
                assertTrue(runCatching { rx.decrypt(0, 2, bytes, rx.status.keyEpoch - 1) }.isFailure)
            }
        } } finally { rx.close() }
    }
    private data class PeerKeys(val key: ByteArray, val iv: ByteArray, val at: Long)
    private fun peerHandshake(channel: HdcpChannel, delayFirstLocality: Boolean = false, badH: Boolean = false): PeerKeys {
        val deadline = System.nanoTime() + 5_000_000_000L
        val rtx = channel.expect(M.AKE_INIT, deadline).body
        channel.expect(M.TX_INFO, deadline)
        channel.send(M.CERT, byteArrayOf(0) + fixture.identity.certificate); channel.info(M.RX_INFO)
        val exchange = channel.read(deadline)
        val km = if (exchange.id == M.NO_STORED_KM) HdcpCrypto.oaep(fixture.identity.privateKey, exchange.body, true)
        else HdcpCrypto.xor(exchange.body.copyOfRange(0, 16), HdcpCrypto.aes(fixture.identity.kh, exchange.body.copyOfRange(16, 32)))
        val rrx = HdcpCrypto.random(8); val kd = HdcpCrypto.kd(km, rtx, rrx)
        channel.send(M.RRX, rrx)
        channel.send(M.H_PRIME, if (badH) ByteArray(32) else HdcpCrypto.h(kd, rtx, byteArrayOf(2, 0, 0), byteArrayOf(2, 0, 0), 1))
        if (badH) return PeerKeys(byteArrayOf(), byteArrayOf(), 0)
        if (exchange.id == M.NO_STORED_KM) channel.send(M.PAIRING, HdcpCrypto.xor(km, HdcpCrypto.aes(fixture.identity.kh, rtx + rrx)))
        var rn = ByteArray(8); var trial = 0
        while (true) {
            val request = channel.read(deadline)
            if (request.id == M.SKE) {
                if (delayFirstLocality) assertTrue(trial >= 2)
                val ks = HdcpCrypto.xor(request.body.copyOfRange(0, 16), HdcpCrypto.xor(HdcpCrypto.dkey(km, rtx, rrx, 2, rn), ByteArray(8) + rrx))
                return PeerKeys(HdcpCrypto.xor(ks, ByteArray(16) { (it * 7).toByte() }), request.body.copyOfRange(16, 24), System.nanoTime())
            }
            assertEquals(M.LC_INIT, request.id); rn = request.body
            if (delayFirstLocality && trial++ == 0) Thread.sleep(20)
            channel.send(M.L_PRIME, HdcpCrypto.l(kd, rrx, rn))
        }
    }
    @Test fun closeInterruptsStalledAuthentication() {
        ServerSocket(0, 1, ip).use { server ->
            val tx = fixture.provider().transmitter(ip, ip)
            val task = CompletableFuture.runAsync { runCatching { tx.authenticate(server.localPort) } }
            server.accept().use { tx.close(); task.get(1, TimeUnit.SECONDS) }
            assertEquals(HdcpState.CLOSED, tx.status.state)
        }
    }
    @Test fun localProvisionedIdentityAuthenticatesWithoutLoggingSecrets() {
        val path = System.getProperty("hdcp.identity") ?: return
        val rxFile = File(path, "rx.bin"); val txFile = File(path, "tx.bin")
        assumeTrue("Local credentials not provisioned", rxFile.isFile && txFile.isFile)
        val rxProvider = SoftwareHdcpProvider.fromBundle(rxFile.readBytes())
        val txProvider = SoftwareHdcpProvider.fromBundle(txFile.readBytes())
        assertFalse(txProvider.capability(HdcpRole.RX).available)
        val rx = rxProvider.receiver(ip, ip); val tx = txProvider.transmitter(ip, ip)
        try {
            tx.authenticate(rx.port); waitFor { rx.status.ready }
            val plain = ByteArray(65537) { it.toByte() }; val encrypted = tx.encrypt(0, plain)
            assertArrayEquals(plain, rx.decrypt(encrypted.streamCounter, encrypted.inputCounter, encrypted.bytes, rx.status.keyEpoch))
        } finally { tx.close(); rx.close() }
    }
    private class Fixture {
        private val ca = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val root get() = ca.public
        private val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val receiverPublic get() = rsa.public
        val wrapping = ByteArray(16) { (it + 1).toByte() }
        val identity: ReceiverIdentity
        val encrypted: ByteArray
        val srm get() = srm(1, emptyList())
        private fun sign(bytes: ByteArray) = Signature.getInstance("SHA256withRSA").run { initSign(ca.private); update(bytes); sign() }
        private fun fixed(n: java.math.BigInteger, size: Int) = n.toByteArray().takeLast(size).toByteArray().let {
            ByteArray(size).apply { it.copyInto(this, size - it.size) }
        }
        init {
            val public = rsa.public as RSAPublicKey; val private = rsa.private as RSAPrivateCrtKey
            val header = byteArrayOf(1, 2, 3, 4, 5) + fixed(public.modulus, 128) + fixed(public.publicExponent, 3) + byteArrayOf(16, 0)
            val cert = header + sign(header)
            val raw = cert + fixed(private.primeP, 64) + fixed(private.primeQ, 64) + fixed(private.primeExponentP, 64) +
                fixed(private.primeExponentQ, 64) + fixed(private.crtCoefficient, 64) + ByteArray(22)
            encrypted = Cipher.getInstance("AES/CBC/NoPadding").run {
                init(Cipher.ENCRYPT_MODE, SecretKeySpec(wrapping, "AES"), IvParameterSpec(ByteArray(16))); doFinal(raw)
            }
            identity = ReceiverIdentity.load(encrypted, wrapping, root)
        }
        fun provider() = SoftwareHdcpProvider(ByteArray(16) { (it * 7).toByte() }, identity, root, srm)
        fun srm(version: Int, ids: List<ByteArray>): ByteArray {
            val length = 391 + ids.size * 5
            val body = byteArrayOf(0x91.toByte(), 0, (version ushr 8).toByte(), version.toByte(), 1,
                (length ushr 16).toByte(), (length ushr 8).toByte(), length.toByte(), (ids.size ushr 2).toByte(),
                (ids.size shl 6).toByte(), 0, 0) + ids.fold(byteArrayOf()) { a, b -> a + b }
            return body + sign(body)
        }
    }
    companion object { private val fixture by lazy { Fixture() } }
}
