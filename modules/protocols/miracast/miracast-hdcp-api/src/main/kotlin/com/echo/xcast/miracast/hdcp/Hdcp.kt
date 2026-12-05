package com.echo.xcast.miracast.hdcp

import java.net.InetAddress

enum class HdcpRole { TX, RX }
enum class HdcpProtection { SOFTWARE, HARDWARE }
enum class HdcpState { AUTHENTICATING, AUTHENTICATED, RENEWING, FAILED, CLOSED }
data class HdcpStatus(val state: HdcpState, val version: String? = null, val reason: String = "", val keyEpoch: Long = 0) {
    val ready get() = state == HdcpState.AUTHENTICATED && version == "2.2"
}
data class HdcpCapability(val role: HdcpRole, val available: Boolean, val reason: String,
    val backend: String = "unavailable", val hardwareVerified: Boolean = false,
    val protection: HdcpProtection = HdcpProtection.HARDWARE)
data class HdcpCiphertext(val bytes: ByteArray, val streamCounter: Int, val inputCounter: Long, val keyEpoch: Long = 0)
/** Opaque key ownership: this API deliberately has no key export, import or raw AES-key operation. */
interface HdcpSession : AutoCloseable {
    val status: HdcpStatus
    /** Idempotent, safe concurrently with all operations, and interrupts any blocked native call. */
    override fun close()
}
interface HdcpTransmitter : HdcpSession {
    /** Blocking, bounded by the backend; close must interrupt authentication/crypto calls. */
    fun authenticate(port: Int)
    fun encrypt(streamId: Int, payload: ByteArray): HdcpCiphertext
}
interface HdcpReceiver : HdcpSession {
    /** Listening before it is advertised in M3. */
    val port: Int
}
/** Only software receivers expose decoded payloads. Hardware receivers never implement this port. */
interface SoftwareHdcpReceiver : HdcpReceiver {
    fun decrypt(streamCounter: Int, inputCounter: Long, payload: ByteArray, keyEpoch: Long): ByteArray
}
/** A protection failure must escape container parser damage/recovery handling. */
class HdcpException(message: String, cause: Throwable? = null) : java.io.IOException(message, cause)
interface HdcpProvider {
    fun capability(role: HdcpRole): HdcpCapability
    fun transmitter(local: InetAddress, peer: InetAddress): HdcpTransmitter
    fun receiver(local: InetAddress, peer: InetAddress): HdcpReceiver
    companion object { val NONE = object : HdcpProvider {
        override fun capability(role: HdcpRole) = HdcpCapability(role, false, "未配置 HDCP 2.2 后端及设备身份材料")
        override fun transmitter(local: InetAddress, peer: InetAddress): HdcpTransmitter = error(capability(HdcpRole.TX).reason)
        override fun receiver(local: InetAddress, peer: InetAddress): HdcpReceiver = error(capability(HdcpRole.RX).reason)
    } }
}

object HdcpNegotiation {
    fun capability(port: Int): String { require(port in 1..65535); return "HDCP2.1 port=$port" }
    fun port(value: String): Int {
        val match = Regex("HDCP2\\.[12]\\s+port=(\\d{1,5})").matchEntire(value.trim())
            ?: error("Peer does not advertise HDCP 2.1 or later")
        return match.groupValues[1].toInt().also { require(it in 1..65535) }
    }
    fun requireAuthenticated(session: HdcpSession) {
        check(session.status.ready) { "HDCP 2.2 required: ${session.status.state} ${session.status.reason}" }
    }
}
