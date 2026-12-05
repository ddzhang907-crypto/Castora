package com.echo.xcast.sender.dlna

import android.net.Network
import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*
import java.net.*
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

data class LanRoute(val local: InetAddress, val network: Network?, val prefix: Int, val interfaceName: String) {
    fun accepts(host: String): Boolean {
        val remote = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        if (remote !is Inet4Address || local !is Inet4Address) return false
        return local.address.indices.all { i ->
            val bits = (prefix - i * 8).coerceIn(0, 8)
            val mask = (255 shl (8 - bits)) and 255
            (remote.address[i].toInt() and mask) == (local.address[i].toInt() and mask)
        }
    }
}

/** Stateless SOAP transport with a pinned route. No dependency on mirror or receiver code. */
class DlnaClient(private val route: () -> LanRoute?) : RendererControl {
    private data class Service(val type: String, val control: String, val actions: Set<String>)
    private data class Description(val transport: Service, val rendering: Service?, val lan: LanRoute)
    private val descriptions = java.util.concurrent.ConcurrentHashMap<String, Description>()
    suspend fun discover(): List<SenderDevice> = withContext(Dispatchers.IO) {
        val lan = route() ?: return@withContext emptyList()
        val urls = linkedSetOf<String>()
        DatagramSocket(null).use { socket ->
            lan.network?.bindSocket(socket)
            socket.bind(InetSocketAddress(lan.local, 0)); socket.soTimeout = 350
            val request = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n").toByteArray()
            repeat(2) { socket.send(DatagramPacket(request, request.size, InetAddress.getByName("239.255.255.250"), 1900)) }
            val until = System.nanoTime() + 3_000_000_000L
            while (System.nanoTime() < until && urls.size < 64) {
                ensureActive()
                val packet = DatagramPacket(ByteArray(8192), 8192)
                try {
                    socket.receive(packet)
                    if (!lan.accepts(packet.address.hostAddress!!)) continue
                    String(packet.data, 0, packet.length).lineSequence().firstOrNull { it.startsWith("location:", true) }
                        ?.substringAfter(':')?.trim()?.let { urls += it }
                } catch (_: SocketTimeoutException) { }
            }
        }
        urls.mapNotNull { url -> runCatching {
            val doc = xml(http(lan, url))
            SenderDevice(doc.text("UDN").removePrefix("uuid:").lowercase(), doc.text("friendlyName"),
                URI(url).host, url)
        }.getOrNull() }.distinctBy { it.id }.sortedBy { it.name }
    }
    override suspend fun prepare(device: SenderDevice) = withContext(Dispatchers.IO) {
        val lan = requireNotNull(route()) { "请连接与电视相同的局域网" }
        require(lan.accepts(device.address)) { "设备不在当前局域网" }
        val root = xml(http(lan, device.description))
        val base = root.text("URLBase").ifBlank { device.description }
        val services = root.getElementsByTagName("service")
        val parsed = (0 until services.length).map { services.item(it) as Element }.map { service ->
            val type = service.text("serviceType")
            val scpd = xml(http(lan, URI(base).resolve(service.text("SCPDURL")).toString()))
            val names = scpd.getElementsByTagName("action")
            Service(type, URI(base).resolve(service.text("controlURL")).toString(),
                (0 until names.length).map { (names.item(it) as Element).text("name") }.toSet())
        }
        val transport = requireNotNull(parsed.firstOrNull { it.type.contains(":AVTransport:") }) { "设备不支持媒体投屏" }
        require(transport.actions.containsAll(setOf("SetAVTransportURI", "Play", "GetPositionInfo", "GetTransportInfo"))) { "设备缺少必要的播放控制能力" }
        descriptions[device.id] = Description(transport, parsed.firstOrNull { it.type.contains(":RenderingControl:") }, lan)
    }
    private suspend fun action(d: SenderDevice, name: String, values: Map<String, String> = emptyMap(), rendering: Boolean = false): Element = withContext(Dispatchers.IO) {
        val description = requireNotNull(descriptions[d.id]) { "请重新选择设备" }
        require(route() == description.lan) { "网络已变化，请重新投屏" }
        val service = if (rendering) requireNotNull(description.rendering) else description.transport
        require(name in service.actions) { "此设备不支持该操作" }
        val args = mapOf("InstanceID" to "0") + values
        val body = "<?xml version=\"1.0\"?><s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\"><s:Body><u:$name xmlns:u=\"${service.type}\">" +
            args.entries.joinToString("") { "<${it.key}>${escape(it.value)}</${it.key}>" } + "</u:$name></s:Body></s:Envelope>"
        xml(http(description.lan, service.control, body, "${service.type}#$name"))
    }
    override suspend fun setMedia(device: SenderDevice, lease: MediaLease) {
        val item = lease.item
        val kind = when (item.kind) { MediaKind.VIDEO -> "videoItem"; MediaKind.MUSIC -> "audioItem.musicTrack"; MediaKind.PHOTO -> "imageItem.photo" }
        val metadata = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" xmlns:dc=\"http://purl.org/dc/elements/1.1/\" xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\"><item id=\"1\" parentID=\"0\" restricted=\"1\"><dc:title>${escape(item.title)}</dc:title><upnp:class>object.item.$kind</upnp:class><upnp:artist>${escape(item.artist)}</upnp:artist>" +
            (lease.artworkUrl?.let { "<upnp:albumArtURI>${escape(it)}</upnp:albumArtURI>" } ?: "") +
            "<res protocolInfo=\"http-get:*:${escape(item.mime)}:*\">${escape(lease.url)}</res></item></DIDL-Lite>"
        action(device, "SetAVTransportURI", mapOf("CurrentURI" to lease.url, "CurrentURIMetaData" to metadata))
    }
    override suspend fun play(device: SenderDevice) { action(device, "Play", mapOf("Speed" to "1")) }
    override suspend fun pause(device: SenderDevice) { action(device, "Pause") }
    override suspend fun stop(device: SenderDevice) { action(device, "Stop") }
    override suspend fun seek(device: SenderDevice, positionMs: Long) { action(device, "Seek", mapOf("Unit" to "REL_TIME", "Target" to time(positionMs))) }
    override suspend fun volume(device: SenderDevice, value: Int) { action(device, "SetVolume", mapOf("Channel" to "Master", "DesiredVolume" to value.toString()), true) }
    override suspend fun mute(device: SenderDevice, value: Boolean) { action(device, "SetMute", mapOf("Channel" to "Master", "DesiredMute" to if (value) "1" else "0"), true) }
    override suspend fun query(device: SenderDevice): RemotePlayback {
        val description = requireNotNull(descriptions[device.id])
        val status = action(device, "GetTransportInfo")
        check(status.text("CurrentTransportStatus") != "ERROR_OCCURRED") { "设备无法播放此文件" }
        val position = action(device, "GetPositionInfo")
        val phase = when (status.text("CurrentTransportState")) {
            "PLAYING" -> CastPhase.PLAYING; "PAUSED_PLAYBACK" -> CastPhase.PAUSED
            "TRANSITIONING" -> CastPhase.PREPARING; else -> CastPhase.ENDED
        }
        val actions = if ("GetCurrentTransportActions" in description.transport.actions)
            action(device, "GetCurrentTransportActions").text("Actions").split(',').map { it.trim() }.toSet()
            else description.transport.actions
        val rendering = description.rendering?.actions.orEmpty()
        val volume = if ("GetVolume" in rendering) action(device, "GetVolume", mapOf("Channel" to "Master"), true).text("CurrentVolume").toIntOrNull() ?: 100 else 100
        val muted = if ("GetMute" in rendering) action(device, "GetMute", mapOf("Channel" to "Master"), true).text("CurrentMute") in setOf("1", "true") else false
        val duration = milliseconds(position.text("TrackDuration"))
        return RemotePlayback(phase, position.text("TrackURI"), milliseconds(position.text("RelTime")), duration,
            volume, muted, "Pause" in actions, "Seek" in actions && duration > 0,
            rendering.containsAll(setOf("GetVolume", "SetVolume")), rendering.containsAll(setOf("GetMute", "SetMute")))
    }
    private fun http(lan: LanRoute, url: String, body: String? = null, soap: String = ""): ByteArray {
        val uri = URI(url)
        require(uri.scheme == "http" && uri.userInfo == null && lan.accepts(uri.host)) { "设备提供的地址不在当前局域网" }
        Socket().use { socket ->
            lan.network?.bindSocket(socket); socket.bind(InetSocketAddress(lan.local, 0))
            socket.connect(InetSocketAddress(uri.host, if (uri.port > 0) uri.port else 80), 3000)
            socket.soTimeout = 3000
            val bytes = body?.toByteArray(Charsets.UTF_8)
            val target = uri.rawPath.ifBlank { "/" } + (uri.rawQuery?.let { "?$it" } ?: "")
            val headers = "${if (body == null) "GET" else "POST"} $target HTTP/1.1\r\nHost: ${uri.host}:${if (uri.port > 0) uri.port else 80}\r\nConnection: close\r\n" +
                (bytes?.let { "Content-Type: text/xml; charset=utf-8\r\nSOAPAction: \"$soap\"\r\nContent-Length: ${it.size}\r\n" } ?: "") + "\r\n"
            socket.getOutputStream().apply { write(headers.toByteArray()); bytes?.let { write(it) }; flush() }
            val input = socket.getInputStream().buffered()
            fun line(): String {
                val result = StringBuilder()
                while (result.length < 8192) { val c = input.read(); if (c < 0 || c == 10) return result.toString().trimEnd('\r'); result.append(c.toChar()) }
                error("设备响应过长")
            }
            val status = line().split(' ').getOrNull(1)?.toIntOrNull() ?: error("设备响应无效")
            val fields = mutableMapOf<String, String>()
            repeat(100) { if (fields.containsKey("")) return@repeat; val l = line(); if (l.isEmpty()) fields[""] = "" else fields[l.substringBefore(':').lowercase()] = l.substringAfter(':').trim() }
            val output = java.io.ByteArrayOutputStream()
            fun copy(count: Int) {
                require(count >= 0 && output.size() + count <= 512 * 1024)
                repeat(count) { val b = input.read(); check(b >= 0); output.write(b) }
            }
            if (fields["transfer-encoding"]?.contains("chunked", true) == true) {
                while (true) { val size = line().substringBefore(';').toInt(16); if (size == 0) break; copy(size); line() }
            } else if (fields["content-length"] != null) copy(fields.getValue("content-length").toInt())
            else { var b = input.read(); while (b >= 0 && output.size() < 512 * 1024) { output.write(b); b = input.read() } }
            check(status in 200..299) { "接收设备拒绝操作（$status）" }
            return output.toByteArray()
        }
    }
    private fun xml(bytes: ByteArray): Element {
        require(!String(bytes).contains("<!DOCTYPE", true))
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(ByteArrayInputStream(bytes)).documentElement
    }
    private fun Element.text(name: String): String = getElementsByTagNameNS("*", name).item(0)?.textContent.orEmpty()
    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    private fun time(ms: Long): String { val s = ms / 1000; return "%d:%02d:%02d".format(java.util.Locale.ROOT, s / 3600, s / 60 % 60, s % 60) }
    private fun milliseconds(value: String): Long = value.split(':').takeIf { it.size == 3 }?.let { p -> ((p[0].toLongOrNull() ?: 0) * 3600 + (p[1].toLongOrNull() ?: 0) * 60 + (p[2].toDoubleOrNull() ?: 0.0).toLong()) * 1000 } ?: 0
}
