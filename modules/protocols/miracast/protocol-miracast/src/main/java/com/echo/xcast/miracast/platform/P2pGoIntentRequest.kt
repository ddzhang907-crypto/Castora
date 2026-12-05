package com.echo.xcast.miracast.platform

/** One incoming request owns the config callback/timeout; obsolete callbacks cannot approve a new peer. */
internal class P2pGoIntentRequest(private val defer: (String) -> Unit) {
    private var generation = 0
    private var peer: String? = null
    val pending: Boolean get() = peer != null

    fun begin(address: String): Int {
        peer = address
        return ++generation
    }

    fun finish(request: Int): Boolean {
        if (request != generation) return false
        val address = peer ?: return false
        peer = null
        defer(address)
        return true
    }

    fun invalidate() { generation++; peer = null }

    companion object { const val GROUP_OWNER_INTENT = 0 }
}
