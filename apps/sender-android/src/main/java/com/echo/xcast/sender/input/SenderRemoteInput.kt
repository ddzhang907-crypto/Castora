package com.echo.xcast.sender.input

import com.echo.xcast.wire.InputEvent
import com.echo.xcast.wire.InputGeometry
import com.echo.xcast.wire.InputLeaseState
import com.echo.xcast.wire.MediaConfig
import com.echo.xcast.wire.obj
import com.echo.xcast.wire.positiveLong
import com.echo.xcast.wire.string

import android.content.Context
import android.content.pm.PackageManager
import com.echo.xcast.input.*
import com.echo.xcast.sender.discovery.LanConnection
import com.echo.xcast.wire.*
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

internal data class SenderControlStatus(val message: String = "反控未开启", val peer: InputPeer? = null)

internal object SenderRemoteInput {
    val state = MutableStateFlow(SenderControlStatus())
    @Volatile var current: SenderInputSession? = null
    fun approve(accepted: Boolean) { current?.approve(accepted) }
    fun revoke(reason: String = "反控已关闭") { current?.close(); state.value = SenderControlStatus(reason) }
}

internal class SenderInputSession(private val context: Context, private val scope: CoroutineScope) : com.echo.xcast.sender.capture.ProjectionInput {
    private val inputLock = Any()
    private var backend: InputInjector? = null
    private var validation: InputLeaseState? = null
    private var approval = CompletableDeferred<Boolean>()
    private var connection: SecureInputConnection? = null
    private var connectingSocket: Socket? = null
    private var job: Job? = null
    private var lease: String? = null
    @Volatile private var geometry: InputGeometry? = null
    private var videoSsrc = 0L
    private var revision = 0L
    @Volatile private var closed = false
    override suspend fun prepare(): Boolean = withContext(Dispatchers.IO) {
        backend = SystemInputAccess.create(context)
        validation = backend?.let { InputLeaseState(it.capabilities) }
        SenderRemoteInput.current = this@SenderInputSession
        SenderRemoteInput.state.value = SenderControlStatus(if (backend == null) "此设备不具备系统输入权限，投屏继续" else "已允许本次投屏反控，等待接收端")
        backend != null
    }
    fun approve(accepted: Boolean) { approval.complete(accepted) }
    override fun invalidateGeometry(): Unit = synchronized(inputLock) {
        release()
        geometry = null
    }
    override fun updateGeometry(config: MediaConfig, width: Int, height: Int): Unit = synchronized(inputLock) {
        if (closed) return
        val old = geometry
        if (old == null || videoSsrc != config.video.ssrc || old.width != width || old.height != height) {
            videoSsrc = config.video.ssrc
            geometry = InputGeometry(++revision, config.video.width, config.video.height, width, height)
            release(); sendCapabilities()
        }
    }
    override fun connect(sessionId: String, host: String, lan: LanConnection, openPort: suspend () -> Int): Unit = synchronized(inputLock) {
        if (closed || backend == null || job != null) return
        job = scope.launch(Dispatchers.IO) {
            try {
                val port = openPort()
                check(port in 1..65535)
                val identity = InputIdentity(context)
                ensureActive()
                val raw = Socket()
                synchronized(inputLock) {
                    if (closed) { raw.close(); error("Input session closed") }
                    connectingSocket = raw
                }
                val remote = InetAddress.getByName(host)
                require(lan.contains(remote)); lan.bindSocket(raw, remote)
                raw.connect(InetSocketAddress(remote, port), 5000)
                val ssl = identity.context().socketFactory.createSocket(raw, host, port, true) as SSLSocket
                val channel = SecureInputConnection(ssl, identity, sessionId); connection = channel
                channel.run(confirm = { peer ->
                    if (closed) false
                    else if (peer.known) true
                    else {
                        SenderRemoteInput.state.value = SenderControlStatus("首次反控：请在两端核对指纹并确认", peer)
                        approval.await() && !closed
                    }
                }, ready = { sendCapabilities() }, receive = { message ->
                    when (message.type) {
                        "REQUEST" -> {
                            synchronized(inputLock) {
                            require(!closed && message.body.positiveLong("geometry") == geometry?.revision)
                            release()
                            lease = message.body.string("lease", 128)
                            requireNotNull(validation).grant(requireNotNull(lease), requireNotNull(geometry).revision)
                            channel.offer("GRANT", buildJsonObject { put("lease", lease) })
                            SenderRemoteInput.state.value = SenderControlStatus("接收端正在控制此设备 · 可随时撤销")
                            }
                        }
                        "RELEASE" -> synchronized(inputLock) { if (message.body.string("lease", 128) == lease) release() }
                        "EVENT" -> {
                            fun inject() = synchronized(inputLock) {
                                require(!closed && lease != null && message.body.string("lease", 128) == lease)
                                require(message.body.positiveLong("geometry") == geometry?.revision)
                                val event = InputEvent.parse(message.body.obj("event"))
                                requireNotNull(validation).accept(message.body.string("lease", 128), message.body.positiveLong("geometry"), event)
                                val injector = requireNotNull(backend)
                                check(context.checkSelfPermission("android.permission.INJECT_EVENTS") == PackageManager.PERMISSION_GRANTED)
                                injector.inject(event, requireNotNull(geometry))
                            }
                            inject()
                        }
                        else -> error("Unexpected input command")
                    }
                })
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { SenderRemoteInput.state.value = SenderControlStatus("反控已断开，投屏继续") }
            finally { close() }
        }
    }
    private fun sendCapabilities(): Unit = synchronized(inputLock) {
        val caps = backend?.capabilities ?: return
        val current = geometry ?: return
        connection?.offer("CAPS", buildJsonObject { put("capabilities", caps.json()); put("geometry", current.json()) })
    }
    private fun release(): Unit = synchronized(inputLock) {
        lease?.let { token -> connection?.offer("RELEASE", buildJsonObject { put("lease", token) }) }
        lease = null; validation?.release(); runCatching { backend?.reset() }
    }
    override fun close(): Unit = synchronized(inputLock) {
        if (closed) return
        closed = true; approval.complete(false)
        runCatching { connection?.close() }; runCatching { connectingSocket?.close() }; job?.cancel()
        release(); runCatching { backend?.close() }; backend = null
        if (SenderRemoteInput.current === this) {
            SenderRemoteInput.current = null
            SenderRemoteInput.state.value = SenderControlStatus("反控已关闭")
        }
    }
}
