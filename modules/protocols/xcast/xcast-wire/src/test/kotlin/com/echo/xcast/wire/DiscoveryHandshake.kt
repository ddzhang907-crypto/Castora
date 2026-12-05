package com.echo.xcast.wire

/** Historical P1 peer fixture used to keep discovery-only interoperability covered. */
class DiscoveryHandshake(
    private val deviceId: String,
    private val name: String,
    private val connectionId: String,
) {
    var introduced = false
        private set
    private var previous: ControlMessage? = null
    private var response: ControlMessage? = null

    fun receive(request: ControlMessage): ControlMessage {
        if (request.version != XCastMessages.VERSION) return XCastMessages.error(request, "UNSUPPORTED_VERSION")
        if (request.id <= 0) return XCastMessages.error(request, "INVALID_MESSAGE")
        previous?.let {
            if (request == it) return requireNotNull(response)
            if (request.id <= it.id) return XCastMessages.error(request, "INVALID_MESSAGE")
        }
        val reply = when {
            request.type == "HELLO" && !introduced -> runCatching {
                require(request.sessionId == null)
                request.body.string("senderId", 128)
                request.body.string("name", 128)
                introduced = true
                XCastMessages.caps(request, deviceId, name, connectionId)
            }.getOrElse { XCastMessages.error(request, "INVALID_MESSAGE") }
            !introduced -> XCastMessages.error(request, "INVALID_STATE")
            request.sessionId != connectionId -> XCastMessages.error(request, "INVALID_STATE")
            request.type == "PING" -> ControlMessage("PONG", request.id, connectionId)
            else -> XCastMessages.error(request, "NOT_READY")
        }
        previous = request
        response = reply
        return reply
    }
}
