package com.echo.xcast.wire

/** Sender authorization for one geometry and one control owner, independent of media. */
class InputLeaseState(capabilities: InputCapabilities) {
    private val sequence = InputSequence(capabilities)
    private var token: String? = null
    private var revision = 0L
    fun grant(token: String, revision: Long) {
        require(token.isNotEmpty() && token.length <= 128 && revision > 0)
        release()
        this.token = token
        this.revision = revision
    }
    fun accept(token: String, revision: Long, event: InputEvent) {
        require(this.token != null && this.token == token && this.revision == revision)
        sequence.accept(event)
    }
    fun release() { token = null; revision = 0; sequence.reset() }
}
