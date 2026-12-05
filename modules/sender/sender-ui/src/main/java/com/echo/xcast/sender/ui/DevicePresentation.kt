package com.echo.xcast.sender.ui

/** Presentation only. The host owns connection jobs and session identities. */
enum class DevicePhase { IDLE, CONNECTING, READY, CASTING, STOPPING, FAILED }

internal fun devicePhase(selected: Boolean, verified: Boolean, casting: Boolean, operation: DevicePhase?): DevicePhase = when {
    !selected -> DevicePhase.IDLE
    operation == DevicePhase.STOPPING -> DevicePhase.STOPPING
    operation == DevicePhase.CONNECTING -> DevicePhase.CONNECTING
    casting -> DevicePhase.CASTING
    verified -> DevicePhase.READY
    operation == DevicePhase.FAILED -> DevicePhase.FAILED
    else -> DevicePhase.IDLE
}
