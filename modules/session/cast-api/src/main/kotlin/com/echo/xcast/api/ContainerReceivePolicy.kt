package com.echo.xcast.api

/** Local TS receiver limits, measured from original RTP arrival; never a buffering target.
 * Mirrors XCast's adaptive receiver WEAK ceiling and fixed scene recovery budget.
 * Miracast has no XCast transport-budget negotiation, so it uses that ceiling locally.
 */
object ContainerReceivePolicy {
    const val VIDEO_AGE_US = 1_500_000L
    const val RECOVERY_US = 3_000_000L
    const val SOFT_AGE_US = 100_000L
    const val SOFT_FRAMES = 3
    const val VIDEO_SAMPLES = 192
    const val QUEUE_BYTES = 8 * 1024 * 1024
    const val AUDIO_AGE_US = 300_000L
    const val AUDIO_SAMPLES = 48
}
