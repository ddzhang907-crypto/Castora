package com.echo.xcast.miracast.hdcp.software

import com.echo.xcast.miracast.hdcp.*
import com.echo.xcast.miracast.wire.HdcpMessages as M
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.PublicKey
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Software IIA 2.2 endpoints. Secrets stay inside this implementation, never in protocol ports. */
class SoftwareHdcpProvider internal constructor(
    private val lc: ByteArray, private val identity: ReceiverIdentity?,
    private val trust: PublicKey, initialSrm: ByteArray,
) : HdcpProvider {
    @Volatile private var revocations = Revocations(initialSrm, trust)
    private data class Pairing(val id: ByteArray, val km: ByteArray, val m: ByteArray, val encrypted: ByteArray)
    private var pairing: Pairing? = null
    init { require(lc.size == 16); HdcpCrypto.selfTest() }
    override fun capability(role: HdcpRole) = HdcpCapability(role, role == HdcpRole.TX || identity != null,
        if (role == HdcpRole.RX && identity == null) "未配置接收端身份" else "软件 HDCP 2.2 · 进程内加解密",
        "software-iia22", false, HdcpProtection.SOFTWARE)
    override fun transmitter(local: InetAddress, peer: InetAddress): HdcpTransmitter = Tx(local, peer)
    override fun receiver(local: InetAddress, peer: InetAddress): SoftwareHdcpReceiver = Rx(local, peer, checkNotNull(identity))

    /** The application supplies signed updates; there is no runtime download or unsigned fallback. */
    @Synchronized fun updateRevocations(bytes: ByteArray) {
        val next = Revocations(bytes, trust)
        require(next.version > revocations.version) { "HDCP SRM rollback" }
        revocations = next
        pairing?.km?.fill(0); pairing = null
    }
    @Synchronized private fun cached(cert: ByteArray): Pairing? = pairing?.takeIf { it.id.contentEquals(cert.copyOfRange(0, 5)) }
        ?.let { it.copy(km = it.km.copyOf(), m = it.m.copyOf(), encrypted = it.encrypted.copyOf()) }
    @Synchronized private fun remember(value: Pairing?) { pairing?.km?.fill(0); pairing = value }

    private abstract inner class Session : HdcpSession {
        protected val lock = Any()
        protected val closed = AtomicBoolean()
        @Volatile final override var status = HdcpStatus(HdcpState.AUTHENTICATING); protected set
        @Volatile protected var socket: Socket? = null
        @Volatile protected var listener: ServerSocket? = null
        protected var worker: Thread? = null
        private var contentKey = ByteArray(0)
        private var riv = ByteArray(0)
        protected val counters = mutableMapOf<Int, Long>()
        protected fun begin() = synchronized(lock) {
            if (closed.get()) throw HdcpException("HDCP session closed")
            contentKey.fill(0); contentKey = byteArrayOf(); riv.fill(0); counters.clear()
            status = status.copy(state = if (status.keyEpoch == 0L) HdcpState.AUTHENTICATING else HdcpState.RENEWING)
        }
        protected fun install(ks: ByteArray, iv: ByteArray) = synchronized(lock) {
            if (closed.get()) throw HdcpException("HDCP session closed")
            contentKey.fill(0); contentKey = HdcpCrypto.xor(ks, lc); riv = iv.copyOf(); counters.clear()
            status = HdcpStatus(HdcpState.AUTHENTICATED, "2.2", keyEpoch = status.keyEpoch + 1)
        }
        protected fun crypt(stream: Int, input: Long, bytes: ByteArray, epoch: Long): ByteArray {
            if (!status.ready || status.keyEpoch != epoch) throw HdcpException("HDCP key epoch is not ready")
            if (bytes.size !in 1..4 * 1024 * 1024) throw HdcpException("HDCP payload exceeds bound")
            if (counters.size >= 16 && stream !in counters) throw HdcpException("Too many HDCP elementary streams")
            val previous = counters[stream] ?: 0L
            if (java.lang.Long.compareUnsigned(input, previous) < 0) throw HdcpException("HDCP counter reused")
            val next = input + (bytes.size.toLong() + 15) / 16
            if (java.lang.Long.compareUnsigned(next, input) <= 0) throw HdcpException("HDCP counter exhausted")
            val result = HdcpCrypto.crypt(contentKey, riv, stream, input, bytes)
            counters[stream] = next
            return result
        }
        protected fun fail(failure: Exception) {
            synchronized(lock) { if (!closed.get()) status = status.copy(state = HdcpState.FAILED,
                reason = failure.message ?: "HDCP authentication failed") }
            socket?.runCatching { close() }; listener?.runCatching { close() }
            synchronized(lock) { contentKey.fill(0); riv.fill(0); counters.clear() }
        }
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            socket?.runCatching { close() }; listener?.runCatching { close() }; worker?.interrupt()
            synchronized(lock) {
                contentKey.fill(0); riv.fill(0); counters.clear()
                status = status.copy(state = HdcpState.CLOSED)
            }
        }
    }

    private inner class Tx(private val local: InetAddress, private val peer: InetAddress) : Session(), HdcpTransmitter {
        private val started = AtomicBoolean()
        private val authenticated = CompletableFuture<Unit>()
        private val streams = mutableMapOf<Int, Int>()
        @Volatile private var peerCertificate: ByteArray? = null
        override fun authenticate(port: Int) {
            require(port in 1..65535 && started.compareAndSet(false, true))
            worker = thread(name = "HDCP-TX", isDaemon = true) {
                try {
                    val connection = Socket().also { socket = it }
                    if (closed.get()) throw HdcpException("HDCP session closed")
                    connection.bind(InetSocketAddress(local, 0)); connection.connect(InetSocketAddress(peer, port), 3000)
                    val channel = HdcpChannel(connection)
                    authenticateOn(channel); authenticated.complete(Unit)
                    while (!closed.get()) {
                        checkRevocation()
                        val request = try { channel.read(System.nanoTime() + TimeUnit.SECONDS.toNanos(1)) }
                        catch (_: SocketTimeoutException) { continue }
                        if (request.id != M.AUTH_STATUS || request.bytes[3].toInt() !in 0..1) throw HdcpException("Unexpected HDCP status")
                        if (request.bytes[3].toInt() == 1) authenticateOn(channel)
                    }
                } catch (failure: Exception) { fail(failure); authenticated.completeExceptionally(failure) }
            }
            try { authenticated.get(10, TimeUnit.SECONDS) }
            catch (failure: Exception) { close(); throw HdcpException("HDCP TX authentication failed", failure.cause ?: failure) }
        }
        private fun authenticateOn(channel: HdcpChannel) {
            begin()
            peerCertificate = null
            synchronized(lock) { streams.clear() }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            for (attempt in 0..1) {
                val rtx = HdcpCrypto.random(8)
                channel.send(M.AKE_INIT, rtx); channel.info(M.TX_INFO)
                val infoDeadline = minOf(deadline, System.nanoTime() + 100_000_000)
                val certificate = channel.expect(M.CERT, infoDeadline).body
                require(certificate[0] == 0.toByte()) { "HDCP Repeaters are unsupported" }
                val cert = certificate.copyOfRange(1, certificate.size)
                ReceiverIdentity.verifyCertificate(cert, trust); revocations.check(cert)
                val rxInfo = channel.expect(M.RX_INFO, infoDeadline).bytes.copyOfRange(3, 6)
                require(rxInfo[0] == 2.toByte()) { "HDCP IIA 2.2 required" }
                val cached = if (attempt == 0) cached(cert) else null
                val km = cached?.km ?: HdcpCrypto.random(16)
                var kd = byteArrayOf()
                try {
                    if (cached != null) channel.send(M.STORED_KM, cached.encrypted + cached.m)
                    else channel.send(M.NO_STORED_KM, HdcpCrypto.oaep(
                        HdcpCrypto.publicKey(cert.copyOfRange(5, 133), cert.copyOfRange(133, 136)), km, false))
                    val hDeadline = minOf(deadline, System.nanoTime() + if (cached == null) 1_000_000_000L else 200_000_000L)
                    val rrx = channel.expect(M.RRX, hDeadline).body
                    kd = HdcpCrypto.kd(km, rtx, rrx)
                    val receivedH = try { channel.expect(M.H_PRIME, hDeadline) } catch (failure: SocketTimeoutException) {
                        if (cached != null) { remember(null); continue } else throw failure
                    }
                    if (!HdcpCrypto.equal(receivedH.body, HdcpCrypto.h(kd, rtx, rxInfo, byteArrayOf(2, 0, 0), cert[136].toInt() ushr 4))) {
                        if (cached != null) { remember(null); continue }
                        throw HdcpException("HDCP H prime mismatch")
                    }
                    if (cached == null) {
                        val pair = channel.expect(M.PAIRING, minOf(deadline, receivedH.receivedNs + 200_000_000)).body
                        remember(Pairing(cert.copyOfRange(0, 5), km.copyOf(), rtx + rrx, pair))
                    }
                    var rn = ByteArray(0)
                    var locality = false
                    for (trial in 0 until 1024) {
                        rn = HdcpCrypto.random(8)
                        val expected = HdcpCrypto.l(kd, rrx, rn) // warm crypto before starting the RTT timer
                        val start = System.nanoTime()
                        channel.send(M.LC_INIT, rn)
                        // Consume a late response before another challenge so replies cannot cross trials.
                        val reply = channel.expect(M.L_PRIME, minOf(deadline, start + 1_000_000_000L))
                        if (reply.receivedNs - start <= 7_000_000 && HdcpCrypto.equal(reply.body, expected)) { locality = true; break }
                    }
                    if (!locality) throw HdcpException("HDCP locality check failed")
                    val ks = HdcpCrypto.random(16); val iv = HdcpCrypto.random(8)
                    val dkey2 = HdcpCrypto.dkey(km, rtx, rrx, 2, rn)
                    try {
                        channel.send(M.SKE, HdcpCrypto.xor(ks, HdcpCrypto.xor(dkey2, ByteArray(8) + rrx)) + iv)
                        val enableAt = System.nanoTime() + 200_000_000
                        while (System.nanoTime() < enableAt) {
                            if (closed.get()) throw HdcpException("HDCP closed during SKE")
                            Thread.sleep(1)
                        }
                        revocations.check(cert)
                        peerCertificate = cert
                        install(ks, iv)
                    } finally { ks.fill(0); dkey2.fill(0) }
                    return
                } finally { km.fill(0); kd.fill(0) }
            }
            throw HdcpException("HDCP pairing recovery failed")
        }
        override fun encrypt(streamId: Int, payload: ByteArray): HdcpCiphertext = synchronized(lock) {
            require(streamId >= 0)
            checkRevocation()
            if (!status.ready) throw HdcpException("HDCP transmitter is not ready")
            if (streamId !in streams && streams.size >= 16) throw HdcpException("Too many HDCP elementary streams")
            val stream = streams.getOrPut(streamId) { streams.size }
            val counter = counters[stream] ?: 0L
            HdcpCiphertext(crypt(stream, counter, payload, status.keyEpoch), stream, counter, status.keyEpoch)
        }
        private fun checkRevocation() {
            try { peerCertificate?.let { revocations.check(it) } }
            catch (failure: Exception) { fail(failure); throw failure }
        }
        override fun close() { super.close(); authenticated.completeExceptionally(HdcpException("HDCP session closed")) }
    }

    private inner class Rx(local: InetAddress, private val peer: InetAddress, private val device: ReceiverIdentity) : Session(), SoftwareHdcpReceiver {
        private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(local, 0)); soTimeout = 1000 }
        override val port = server.localPort
        init {
            listener = server
            worker = thread(name = "HDCP-RX", isDaemon = true) {
                var km = byteArrayOf(); var kd = byteArrayOf()
                try {
                    var connection: Socket? = null
                    while (!closed.get() && connection == null) {
                        val candidate = try { server.accept() } catch (_: SocketTimeoutException) { continue }
                        if (candidate.inetAddress != peer) candidate.close() else connection = candidate
                    }
                    val connected = connection ?: throw HdcpException("HDCP listener closed")
                    socket = connected
                    if (closed.get()) throw HdcpException("HDCP session closed")
                    server.close()
                    val channel = HdcpChannel(connected)
                    var stage = 0
                    var rtx = ByteArray(8); var rrx = ByteArray(8); var rn = ByteArray(8)
                    var txInfo = ByteArray(3)
                    var deadline = System.nanoTime() + 10_000_000_000L
                    while (!closed.get()) {
                        val message = try { channel.read(if (stage == 4) System.nanoTime() + 1_000_000_000 else deadline) }
                        catch (timeout: SocketTimeoutException) { if (stage == 4) continue else throw timeout }
                        when (message.id) {
                            M.AKE_INIT -> {
                                begin(); km.fill(0); kd.fill(0); km = byteArrayOf(); kd = byteArrayOf()
                                rtx = message.body; rrx = HdcpCrypto.random(8); rn = ByteArray(8); txInfo = ByteArray(3)
                                deadline = System.nanoTime() + 10_000_000_000L; stage = 1
                                channel.send(M.CERT, byteArrayOf(0) + device.certificate)
                            }
                            M.TX_INFO -> {
                                require(stage == 1 && txInfo[0] == 0.toByte())
                                txInfo = message.bytes.copyOfRange(3, 6)
                                require(txInfo[0] == 2.toByte()) { "HDCP IIA 2.2 required" }
                                channel.info(M.RX_INFO)
                            }
                            M.NO_STORED_KM, M.STORED_KM -> {
                                require(stage == 1 && txInfo[0] == 2.toByte())
                                channel.send(M.RRX, rrx)
                                km = if (message.id == M.NO_STORED_KM) HdcpCrypto.oaep(device.privateKey, message.body, true)
                                else HdcpCrypto.xor(message.bytes.copyOfRange(1, 17), HdcpCrypto.aes(device.kh, message.bytes.copyOfRange(17, 33)))
                                require(km.size == 16)
                                kd = HdcpCrypto.kd(km, rtx, rrx)
                                channel.send(M.H_PRIME, HdcpCrypto.h(kd, rtx, byteArrayOf(2, 0, 0), txInfo, device.certificate[136].toInt() ushr 4))
                                if (message.id == M.NO_STORED_KM) channel.send(M.PAIRING,
                                    HdcpCrypto.xor(km, HdcpCrypto.aes(device.kh, rtx + rrx)))
                                stage = 2
                            }
                            M.LC_INIT -> {
                                require(stage in 2..3)
                                rn = message.body
                                channel.send(M.L_PRIME, HdcpCrypto.l(kd, rrx, rn)); stage = 3
                            }
                            M.SKE -> {
                                require(stage == 3)
                                val derived = HdcpCrypto.dkey(km, rtx, rrx, 2, rn)
                                val ks = HdcpCrypto.xor(message.bytes.copyOfRange(1, 17), HdcpCrypto.xor(derived, ByteArray(8) + rrx))
                                try { install(ks, message.bytes.copyOfRange(17, 25)) }
                                finally { derived.fill(0); ks.fill(0); km.fill(0); kd.fill(0) }
                                stage = 4
                            }
                            else -> throw HdcpException("Unexpected HDCP RX message ${message.id}")
                        }
                    }
                } catch (failure: Exception) { fail(failure) }
                finally { km.fill(0); kd.fill(0) }
            }
        }
        override fun decrypt(streamCounter: Int, inputCounter: Long, payload: ByteArray, keyEpoch: Long): ByteArray = synchronized(lock) {
            crypt(streamCounter, inputCounter, payload, keyEpoch)
        }
    }

    companion object {
        /** Local bundle: XH22 + lc128 [+ wrapping key + 864-byte encrypted RX keyset]. */
        fun fromBundle(bundle: ByteArray): SoftwareHdcpProvider {
            require(bundle.size == 20 || bundle.size == 900) { "Invalid HDCP identity bundle" }
            require(bundle.copyOfRange(0, 4).contentEquals("XH22".toByteArray(Charsets.US_ASCII)))
            val trust = HdcpTrust.production
            val identity = if (bundle.size == 900) {
                val wrapping = bundle.copyOfRange(20, 36)
                try { ReceiverIdentity.load(bundle.copyOfRange(36, 900), wrapping, trust) } finally { wrapping.fill(0) }
            } else null
            val srm = checkNotNull(SoftwareHdcpProvider::class.java.getResourceAsStream("/hdcp2.srm")) { "Missing HDCP SRM" }.use { it.readBytes() }
            return SoftwareHdcpProvider(bundle.copyOfRange(4, 20), identity, trust, srm)
        }
    }
}
