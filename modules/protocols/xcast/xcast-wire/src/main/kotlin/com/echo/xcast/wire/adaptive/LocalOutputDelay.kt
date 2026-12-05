package com.echo.xcast.wire.adaptive

/** Caller serializes access. Local playback allowance never changes a wire timestamp.
 * After disabling a hold, give the consumer one bounded interval to drain the old queue. */
internal class LocalOutputDelay {
    private var requestedUs = 0L
    private var drainingUs = 0L
    private var drainUntilUs = 0L
    fun update(additionalUs: Long, nowUs: Long) {
        require(additionalUs in 0..200_000)
        if (additionalUs == requestedUs) return
        if (additionalUs < requestedUs) {
            drainingUs = requestedUs
            drainUntilUs = nowUs + requestedUs
        }
        requestedUs = additionalUs
    }
    fun value(nowUs: Long) = maxOf(requestedUs, if (nowUs < drainUntilUs) drainingUs else 0L)
}
