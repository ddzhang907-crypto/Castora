package app.castora.media

import android.net.Network
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

internal class MediaNetwork(private val local: Inet4Address, private val prefix: Int) {
    private fun bits(a: InetAddress) = a.address.fold(0L) { acc, b -> (acc shl 8) or (b.toInt() and 255).toLong() }
    fun allowed(a: InetAddress): Boolean {
        if (a == local || a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isMulticastAddress) return false
        if (a !is Inet4Address) return (a.address[0].toInt() and 0xe0) == 0x20 // globally routable IPv6
        val value = bits(a)
        val first = value ushr 24
        if (first == 0L || first >= 224 || value == 0xa9fea9feL) return false
        val mask = (0xffffffffL shl (32 - prefix)) and 0xffffffffL
        val same = (value and mask) == (bits(local) and mask)
        val host = value and mask.inv()
        if (same && prefix < 31 && (host == 0L || host == (0xffffffffL xor mask))) return false
        return same || (!a.isSiteLocalAddress && value ushr 22 != 0x191L)
    }
    fun valid(url: HttpUrl): Boolean {
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.port < 1024 && url.port !in setOf(80,443)) return false
        if (url.host == "localhost" || url.host.endsWith(".localhost")) return false
        if (url.host.contains(':') || url.host.all { it.isDigit() || it == '.' }) {
            return runCatching { allowed(InetAddress.getByName(url.host)) }.getOrDefault(false)
        }
        return true
    }
    fun client(network: Network?): OkHttpClient = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .apply { if (network != null) socketFactory(network.socketFactory) }
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String) = (network?.getAllByName(hostname) ?: InetAddress.getAllByName(hostname)).filter(::allowed)
                .ifEmpty { throw UnknownHostException("Media destination is unavailable") }
        })
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(9, TimeUnit.SECONDS)
        .followRedirects(false).followSslRedirects(false)
        .addInterceptor { chain ->
            var request = chain.request()
            for (hop in 0..5) {
                if (!valid(request.url)) throw IOException("Media destination is unavailable")
                val response = chain.proceed(request)
                if (response.code !in setOf(301,302,303,307,308)) return@addInterceptor response
                val next = response.header("Location")?.let(request.url::resolve)
                response.close()
                if (next == null || (request.url.isHttps && !next.isHttps)) throw IOException("Invalid media redirect")
                request = request.newBuilder().url(next).build()
            }
            throw IOException("Too many media redirects")
        }.build()
    fun valid(uri: String) = uri.toHttpUrlOrNull()?.let(::valid) == true
}
