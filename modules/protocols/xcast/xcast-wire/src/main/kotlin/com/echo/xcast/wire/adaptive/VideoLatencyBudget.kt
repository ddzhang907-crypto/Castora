package com.echo.xcast.wire.adaptive

/** Local monotonic durations, never absolute deadlines exchanged between devices. */
object VideoLatencyBudget {
    const val SOFT_AGE_US = 100_000L
    const val HARD_AGE_US = 200_000L
    const val RECOVERY_US = 500_000L
    const val NORMAL_ASSEMBLY_US = 80_000L
    const val NORMAL_SEND_US = 75_000L
    const val KEY_SEND_US = 350_000L
    const val COMPLETION_RESERVE_US = 20_000L
    const val SCENE_RECOVERY_US = 3_000_000L
    const val SCENE_KEY_SEND_US = 1_500_000L
    const val SCENE_REPAIR_US = 2_000_000L
    const val SCENE_COMPLETION_RESERVE_US = 5_000L
    fun recoveryUs(adaptive: Boolean) = if (adaptive) SCENE_RECOVERY_US else RECOVERY_US
    const val SOFT_FRAMES = 3
    const val MAX_FRAMES = 16
    // Cover 60fps throughout the fixed 3s recovery, with headroom for the in-flight AU.
    // Storage still grows only on demand and remains bounded by MAX_BYTES.
    fun maxFrames(adaptive: Boolean) = if (adaptive) 192 else MAX_FRAMES
    const val MAX_BYTES = 8 * 1024 * 1024
}
