package com.echo.xcast.api

import kotlinx.coroutines.flow.StateFlow

data class ReceiverSettings(val deviceName: String, val enabled: Boolean = true,
    val networkAvailable: Boolean = false, val permissionGranted: Boolean = false,
    val foreground: Boolean = false, val debugEnabled: Boolean = false, val removeAds: Boolean = false,
    val videoQuality: ReceiverVideoQuality = ReceiverVideoQuality.NORMAL,
    val hevcEnabled: Boolean = false, val uhdEnabled: Boolean = false,
    val hevcAvailable: Boolean = false, val uhdAvailable: Boolean = false,
    val backgroundCastingEnabled: Boolean = false, val backgroundCastingSupported: Boolean = false,
    val castingConfirmationEnabled: Boolean = false)

data class ControlTarget(val sessionId: SessionId, val mediaVersion: Long, val trackVersion: Long? = null)
fun CastSession.controlTarget() = ControlTarget(id, mediaVersion, protocolPlayback?.trackVersion)

/** Optional output selection for a host with a focused session, including silent or preparing tiles. */
interface PresentationFocusControl {
    suspend fun focusPresentation(sessionId: SessionId): CommandResult
}

/** UI-facing application port. No protocol, Android, resource or player implementation types. */
interface CastController {
    val state: StateFlow<CastSnapshot>
    val settings: StateFlow<ReceiverSettings>
    val pendingVideoChanges: StateFlow<List<ControlTarget>>
        get() = kotlinx.coroutines.flow.MutableStateFlow(emptyList())
    suspend fun setReceiverEnabled(enabled: Boolean)
    suspend fun setBackgroundCastingEnabled(enabled: Boolean) = Unit
    suspend fun setCastingConfirmationEnabled(enabled: Boolean) = Unit
    suspend fun confirmCasting(requestId: Long, allow: Boolean): CommandResult =
        CommandResult.Rejected(RejectReason.UNSUPPORTED, "Casting confirmation unavailable")
    /** Null restores the host/system default. False means persistence failed. */
    suspend fun setReceiverName(name: String?): Boolean = false
    suspend fun setDebugEnabled(enabled: Boolean) = Unit
    suspend fun setRemoveAds(enabled: Boolean) = Unit
    suspend fun setVideoQuality(quality: ReceiverVideoQuality) = Unit
    suspend fun setHevcEnabled(enabled: Boolean) = Unit
    suspend fun setUhdEnabled(enabled: Boolean) = Unit
    suspend fun command(sessionId: SessionId, command: CastCommand): CommandResult
    suspend fun command(target: ControlTarget, command: CastCommand): CommandResult = command(target.sessionId, command)
    suspend fun selectAudio(sessionId: SessionId): CommandResult
    suspend fun activateAudio(target: ControlTarget): CommandResult =
        CommandResult.Rejected(RejectReason.UNSUPPORTED, "Audio activation unavailable")
    suspend fun disconnectAll(): CommandResult
    suspend fun cancelStartup(sessionId: SessionId, startupId: StartupId): CommandResult =
        CommandResult.Rejected(RejectReason.UNSUPPORTED, "Startup cancellation unavailable")
    suspend fun presentationVisible(sessionId: SessionId, visible: Boolean) = Unit
    suspend fun playDebugUrl(uri: String): CommandResult
}
