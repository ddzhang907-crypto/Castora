package com.echo.xcast.ui.api

import com.echo.xcast.api.ProtocolId

/** Host-owned, localized connection instructions. Features never inspect protocol implementations. */
data class ConnectionGuide(
    val protocol: ProtocolId,
    val title: String,
    val steps: String,
    val direct: Boolean = false,
    /** Discovery/diagnostic stages can listen without accepting media. */
    val mediaAvailable: Boolean = true,
    /** Optional live pairing data; never extracted from localized instructions. */
    val webPairing: WebPairing? = null,
)

data class WebPairing(val url: String, val code: String? = null, val expiresAt: Long? = null,
    val status: String = "") {
    fun visibleCode(now: Long): String? = code?.takeIf {
        it.length == 8 && it.all { digit -> digit in '0'..'9' } && (expiresAt ?: 0) > now
    }?.chunked(4)?.joinToString(" ")
}

enum class NetworkKind { NONE, WIFI, ETHERNET }

data class ReceiverUiInfo(
    val network: NetworkKind = NetworkKind.NONE,
    val localAddress: String? = null,
    val guides: List<ConnectionGuide> = emptyList(),
    val permissionRequired: Boolean = false,
    val preferredGuide: ProtocolId? = null,
)
