package com.echo.xcast.webcast.protocol

import com.echo.xcast.api.*
import com.echo.xcast.webcast.api.*
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.*
import okhttp3.*

data class WebcastGuide(val code: String? = null, val expiresAt: Long? = null,
    val online: Boolean = false, val busy: Boolean = false, val detail: String = "正在连接投屏服务")

/** Cloud transport owns no media objects. All core commands remain scoped to a unique source/startup. */
class WebcastProtocolAdapter(
    private val scope: CoroutineScope,
    val website: String,
    private val name: String,
    private val streams: WebcastStreams,
    private val mediaAvailable: () -> Boolean,
    private val allowLoopbackDevelopment: Boolean = false,
) : ProtocolAdapter {
    override val id = ProtocolId("webcast")
    private val mutableGuide = MutableStateFlow(WebcastGuide())
    val guide = mutableGuide.asStateFlow()
    private val health = MutableStateFlow(ReceiverState.STOPPED)
    override val receiverState = health.asStateFlow()
    private val http by lazy {
        OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()
    }
    private var job: Job? = null
    private var codeExpiry: Job? = null
    private var sink: CommandSink? = null
    @Volatile private var socket: WebSocket? = null
    @Volatile private var receiverToken: String? = null
    private val active = java.util.concurrent.ConcurrentHashMap<WebcastIdentity, Active>()
    @Volatile private var snapshot = CastSnapshot()
    private var run = 0L
    @Volatile private var advertisedBusy: Boolean? = null
    private data class Active(val identity: WebcastIdentity, val context: RequestContext,
        @Volatile var token: String? = null, var resource: WebcastStreams.Registration? = null,
        @Volatile var bound: Boolean = false, @Volatile var closing: Boolean = false, var reportedPlaying: Boolean = false,
        @Volatile var cloudAvailable: Boolean = true)
    private sealed interface Wire {
        data object Open : Wire
        data object RetryCode : Wire
        data class Text(val text: String) : Wire
    }

    init {
        val url = java.net.URI(website)
        require((url.scheme == "https" || allowLoopbackDevelopment && url.scheme == "http" && url.host in listOf("127.0.0.1", "localhost")) &&
            url.host != null && url.rawUserInfo == null && url.rawQuery == null && url.rawFragment == null)
        require(url.path.isNullOrEmpty() || url.path == "/") { "Use an HTTPS origin, without a path" }
    }

    override suspend fun start(sink: CommandSink) {
        stop()
        this.sink = sink
        val generation = ++run
        health.value = ReceiverState.STARTING
        mutableGuide.value = WebcastGuide()
        val client = withContext(Dispatchers.IO) { http }
        job = scope.launch {
            while (isActive && generation == run) {
                val wire = Channel<Wire>(160 * streams.maxSessions)
                val ws = client.newWebSocket(Request.Builder().url(website.trimEnd('/') + "/api/webcast/v1/signal").build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { if (!wire.trySend(Wire.Open).isSuccess) webSocket.cancel() }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (text.toByteArray(Charsets.UTF_8).size > 65_536 || !wire.trySend(Wire.Text(text)).isSuccess) { webSocket.cancel(); wire.close() }
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) { webSocket.cancel(); wire.close() }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { wire.close() }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); wire.close() }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { wire.close() }
                })
                socket = ws
                val codeRetry = launch {
                    guide.map { it.online && !it.busy && it.code == null }.distinctUntilChanged().collectLatest { missing ->
                        if (missing) while (isActive) {
                            delay(CODE_RETRY_INTERVAL_MS)
                            wire.send(Wire.RetryCode)
                        }
                    }
                }
                try {
                    for (event in wire) {
                        if (generation != run) break
                        when (event) {
                            Wire.Open -> {
                                val busy = atCapacity()
                                advertisedBusy = busy
                                send("register") { put("name", name.take(64)); put("busy", busy) }
                            }
                            Wire.RetryCode -> {
                                if (guide.value.online && guide.value.code == null && !atCapacity())
                                    announceAvailability(force = true)
                            }
                            is Wire.Text -> {
                                val json = WebcastWire.parse(event.text)
                                if (json == null || json.int("version") != 1) { ws.cancel(); break }
                                try { handle(json) } catch (cancelled: CancellationException) { throw cancelled }
                                catch (_: Exception) {
                                    matching(json, requireToken = false)?.let { end(it, "invalid-signal") }
                                }
                            }
                        }
                    }
                } finally {
                    codeRetry.cancel()
                    ws.cancel(); wire.cancel()
                    if (socket === ws) socket = null
                    receiverToken = null; advertisedBusy = null
                    active.values.forEach { it.cloudAvailable = false }
                    codeExpiry?.cancel(); codeExpiry = null
                    health.value = if (active.values.any { it.bound }) ReceiverState.LISTENING else ReceiverState.STARTING
                    mutableGuide.value = WebcastGuide(busy = atCapacity(), detail = if (active.isNotEmpty()) "云端断开，当前投屏由局域网维持" else "投屏服务暂不可用，正在重连")
                    // Transport failure never tears down a bound peer. Its ICE/data-channel watchdog owns liveness.
                    active.values.filterNot { it.bound }.forEach { end(it, "signaling-disconnected") }
                }
                delay(CODE_RETRY_INTERVAL_MS)
            }
        }
    }

    private suspend fun handle(json: JsonObject) {
        when (json.string("type")) {
            "registered" -> {
                receiverToken = json.string("token")?.takeIf { it.length in 16..128 } ?: error("Invalid registration")
                val code = json.string("code")?.takeIf { it.matches(Regex("[0-9]{8}")) }
                val expiresAt = json.long("expiresAt")
                val usableCode = code.takeIf { !atCapacity() && expiresAt != null && expiresAt > System.currentTimeMillis() }
                mutableGuide.value = WebcastGuide(usableCode, expiresAt.takeIf { usableCode != null }, true, atCapacity(),
                    if (active.isNotEmpty()) "正在网页投屏" else if (code != null) "在浏览器输入网址和投屏码" else "等待可用投屏码")
                health.value = if (usableCode != null || active.isNotEmpty()) ReceiverState.LISTENING else ReceiverState.STARTING
                codeExpiry?.cancel()
                codeExpiry = usableCode?.let { currentCode -> scope.launch {
                    delay((requireNotNull(expiresAt) - System.currentTimeMillis()).coerceAtLeast(0))
                    val current = mutableGuide.value
                    if (current.code == currentCode && current.expiresAt == expiresAt) {
                        mutableGuide.value = current.copy(code = null, expiresAt = null, detail = "等待新的投屏码")
                        if (active.isEmpty()) health.value = ReceiverState.STARTING
                    }
                } }
            }
            "pair-request" -> {
                val identity = identity(json) ?: error("Invalid identity")
                val busy = active.containsKey(identity) || atCapacity()
                if (busy || !mediaAvailable()) {
                    if (busy) sink?.reportCapacityExceeded()
                    send("reject") { key(identity, receiverToken ?: return@send); put("reason", if (busy) "BUSY" else "UNSUPPORTED_MEDIA") }
                    return
                }
                val source = SourceId(identity.sessionId)
                val context = RequestContext(source = source, sourceLabel = "网页投屏", origin = CommandOrigin.REMOTE_PROTOCOL,
                    startupId = StartupId("webcast:${identity.sessionId}:${identity.generation}"),
                    controlEpoch = snapshot.controlEpoch, sourceEpoch = snapshot.sourceEpochs[SessionOwner(id, source)] ?: 0L)
                val current = Active(identity, context)
                active[identity] = current
                val now = System.nanoTime() / 1_000_000
                val result = sink?.submit(CastCommand.BeginStartup(StartupRequest(context.startupId!!, now,
                    RenderPreparationHint(RenderInputKind.MANAGED, MediaKind.MIRROR, backendKey = WEBCAST_BACKEND), "webcast")), context)
                if (active[current.identity] !== current || current.closing) return
                if (result != CommandResult.Accepted) {
                    send("reject") { key(identity, receiverToken ?: return@send); put("reason", "BUSY") }
                    active.remove(current.identity, current)
                } else {
                    send("accept") { key(identity, receiverToken ?: return@send) }
                    mutableGuide.value = WebcastGuide(online = true, busy = atCapacity(), detail = "已配对，等待电脑选择屏幕")
                    announceAvailability(force = true)
                }
            }
            "paired" -> {
                val current = matching(json, requireToken = false) ?: return
                current.token = json.string("token")?.takeIf { it.length in 16..128 } ?: error("Invalid session token")
            }
            "offer" -> {
                val current = matching(json) ?: return
                check(!current.bound)
                val sdp = json.string("sdp")?.takeIf { it.length in 1..49_152 } ?: error("Invalid SDP")
                val resource = streams.register(current.identity, { signal -> sendSignal(current, signal) }) {
                    scope.launch {
                        if (active[current.identity] === current) end(current, "media-released")
                        announceAvailability()
                    }
                }
                current.resource = resource
                check(resource.offer(WebcastSignal.Offer(sdp)))
                val media = MediaItem(MediaInput.ManagedStream(resource.resource, WEBCAST_BACKEND), "网页投屏", kind = MediaKind.MIRROR)
                current.bound = true
                val result = sink?.submit(CastCommand.SetMedia(media), current.context)
                if (active[current.identity] !== current || current.closing) return
                if (result != CommandResult.Accepted) end(current, "media-rejected")
                else sink?.submit(CastCommand.StartupProgress(StartupMilestone.PROTOCOL_READY, System.nanoTime() / 1_000_000), current.context)
            }
            "ice" -> {
                val current = matching(json) ?: return
                val candidate = json.string("candidate")
                check(candidate == null || candidate.length <= 2048)
                val mid = json.string("sdpMid"); val line = json.int("sdpMLineIndex")
                check(mid == null || mid.length <= 64); check(line == null || line in 0..8)
                if (current.resource?.offer(WebcastSignal.Ice(candidate, mid, line)) != true) end(current, "signal-overflow")
            }
            "end" -> end(matching(json), "sender-ended", notify = false)
            "signal-offline" -> {
                matching(json, requireToken = false)?.let { current ->
                    current.cloudAvailable = false
                    if (!current.bound) end(current, "signaling-disconnected", notify = false)
                    else announceAvailability(force = true)
                }
            }
            "error" -> {
                // Errors have no session identity in v1. Never close an unrelated peer.
                // Scoped signal-offline and the core startup deadline retire failed preparations.
                // An older server may reject availability while a mirror is playing; that
                // leaves the existing mirror usable until the multi-session server is deployed.
            }
            else -> error("Unexpected message")
        }
    }

    private var receiverFull = false
    fun capacityChanged(full: Boolean) {
        if (receiverFull != full) {
            receiverFull = full
            announceAvailability()
        }
    }

    private fun atCapacity(): Boolean = receiverFull || active.size >= streams.maxSessions ||
        streams.occupied + active.values.count { it.resource == null } >= streams.maxSessions

    private fun announceAvailability(force: Boolean = false) {
        val token = receiverToken ?: return
        val busy = atCapacity()
        if (force || advertisedBusy != busy) {
            advertisedBusy = busy
            send("availability") { put("token", token); put("busy", busy) }
        }
        mutableGuide.value = mutableGuide.value.let {
            if (busy) it.copy(code = null, expiresAt = null, busy = true) else it.copy(busy = false)
        }
    }

    private fun sendSignal(current: Active, signal: WebcastSignal): Boolean {
        if (active[current.identity] !== current || current.closing || !current.cloudAvailable) return false
        val token = current.token ?: return false
        return when (signal) {
            is WebcastSignal.Answer -> send("answer") { key(current.identity, token); put("sdp", signal.sdp) }
            is WebcastSignal.Ice -> send("ice") {
                key(current.identity, token); put("candidate", signal.candidate?.let(::JsonPrimitive) ?: JsonNull)
                put("sdpMid", signal.mid?.let(::JsonPrimitive) ?: JsonNull); put("sdpMLineIndex", signal.line?.let(::JsonPrimitive) ?: JsonNull)
            }
            is WebcastSignal.Status -> send("status") { key(current.identity, token); put("state", if (signal.playing) "playing" else "connecting") }
            is WebcastSignal.End -> send("end") { key(current.identity, token); put("reason", signal.reason.take(128)) }
            is WebcastSignal.Offer -> false
        }
    }
    private fun send(type: String, fields: JsonObjectBuilder.() -> Unit): Boolean {
        val ws = socket ?: return false
        if (ws.queueSize() > 262_144) { ws.cancel(); return false }
        return ws.send(buildJsonObject { put("version", 1); put("type", type); put("requestId", UUID.randomUUID().toString()); fields() }.toString())
    }
    private fun JsonObjectBuilder.key(identity: WebcastIdentity, token: String) {
        put("sessionId", identity.sessionId); put("generation", identity.generation); put("token", token)
    }
    private fun identity(json: JsonObject) = json.string("sessionId")?.takeIf { it.length in 1..128 }?.let { id ->
        json.int("generation")?.takeIf { it > 0 }?.let { WebcastIdentity(id, it) }
    }
    private fun matching(json: JsonObject, requireToken: Boolean = true): Active? = identity(json)?.let(active::get)?.takeIf {
        !it.closing && it.identity == identity(json) && (!requireToken || it.token != null && it.token == json.string("token"))
    }

    private suspend fun end(current: Active?, reason: String, notify: Boolean = true) {
        if (current == null || active[current.identity] !== current || current.closing) return
        if (notify) sendSignal(current, WebcastSignal.End(reason))
        current.closing = true
        current.resource?.close()
        sink?.submit(CastCommand.EndSession, current.context)
        // Registry retains an acquired resource until playback has actually disposed its native resources.
        active.remove(current.identity, current)
        current.cloudAvailable = false
        announceAvailability(force = true)
    }
    override fun publish(snapshot: CastSnapshot) {
        this.snapshot = snapshot
        for (current in active.values) {
            val session = snapshot.forOwner(SessionOwner(id, current.context.source)) ?: continue
            if (session.presentation == PresentationState.PRESENTING && !current.reportedPlaying) {
                current.reportedPlaying = true; sendSignal(current, WebcastSignal.Status(true))
                mutableGuide.value = mutableGuide.value.copy(busy = atCapacity(), detail = "正在网页投屏")
            }
            if (session.presentation == PresentationState.ERROR || session.presentation == PresentationState.ENDED)
                scope.launch { end(current, "playback-ended") }
        }
    }
    override suspend fun disconnect(target: DisconnectTarget, reason: DisconnectReason) {
        active.values.firstOrNull { target.owner == SessionOwner(id, it.context.source) && (target.startupId == null || target.startupId == it.context.startupId) }
            ?.let { end(it, reason.name.lowercase()) }
    }
    override suspend fun abort(target: DisconnectTarget) = disconnect(target, DisconnectReason.STARTUP_FAILED)
    override suspend fun stop() {
        ++run
        codeExpiry?.cancel(); codeExpiry = null
        // Cancel transport before awaiting core; stop is also called from core shutdown.
        job?.cancel(); socket?.cancel(); socket = null; job?.join(); job = null
        val retiring = active.values.toList(); active.clear()
        retiring.forEach { it.closing = true; it.cloudAvailable = false; it.resource?.close() }
        sink = null; receiverToken = null; advertisedBusy = null
        health.value = ReceiverState.STOPPED; mutableGuide.value = WebcastGuide(detail = "网页投屏已关闭")
    }
}

private const val CODE_RETRY_INTERVAL_MS = 15_000L

private fun JsonObject.string(name: String): String? = (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.int(name: String): Int? = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
private fun JsonObject.long(name: String): Long? = (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
