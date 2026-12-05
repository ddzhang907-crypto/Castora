package com.echo.xcast.ui.api

import android.content.Context
import android.view.View
import com.echo.xcast.api.CastController
import com.echo.xcast.api.SessionId
import com.echo.xcast.api.ProtocolId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

interface SessionSurface {
    fun applyAppearance(appearance: UiAppearance) { view.applyAppearance(appearance) }
    val view: View
    val geometry: StateFlow<ContentGeometry> get() = ContentGeometry.UNKNOWN
    /** Loaded media version connected to this view's backend, cleared on detach. */
    val boundMediaVersion: StateFlow<Long?>? get() = null
    fun present(options: SurfacePresentation) = Unit
    fun bind(sessionId: SessionId)
    fun unbind()
    fun close()
}

fun interface SessionSurfaceFactory {
    fun create(context: Context, scope: CoroutineScope): SessionSurface
}

interface CastDependencies {
    suspend fun answerCastingRequest(requestId: Long, allow: Boolean) {
        controller.confirmCasting(requestId, allow)
    }
    val appearanceSource: AppearanceSource get() = AppearanceSource.DEFAULT
    val extensionSettings: ExtensionSettings get() = ExtensionSettings.NONE
    val remoteInput: com.echo.xcast.api.RemoteInputPort get() = com.echo.xcast.api.RemoteInputPort.NONE
    val diagnostics: com.echo.xcast.api.DiagnosticsSource get() = com.echo.xcast.api.DiagnosticsSource.NONE
    val startupTrace: com.echo.xcast.api.StartupTraceSink get() = com.echo.xcast.api.StartupTraceSink.NONE
    val controller: CastController
    val surfaces: SessionSurfaceFactory
    val debugToolsEnabled: Boolean
    val receiverUiInfo: StateFlow<ReceiverUiInfo>
    /** Localized capability notes supplied by the composition root for enabled modes. */
    val receiverNotes: Map<ProtocolId, String> get() = emptyMap()
}

interface CastDependenciesOwner { val castDependencies: CastDependencies }
interface CastNavigator {
    /** A retiring host can release its own views without changing the replacement host's visibility. */
    fun ownsPlaybackView(): Boolean = true
    fun playbackSurfaceBound(sessionId: SessionId, mediaVersion: Long) = Unit
    fun openReceiverSettings() = Unit
    fun requestBackgroundCasting() = Unit
    fun requestNetworkPermission()
    fun openNetworkSettings()
    fun openPermissionSettings()
}

/** A nested SDK page can own dependencies without replacing the host Application. */
fun androidx.fragment.app.Fragment.castDependencies(): CastDependencies {
    var candidate: androidx.fragment.app.Fragment? = this
    while (candidate != null) {
        if (candidate is CastDependenciesOwner) return candidate.castDependencies
        candidate = candidate.parentFragment
    }
    return requireContext().castDependencies()
}

fun androidx.fragment.app.Fragment.castNavigator(): CastNavigator? {
    var candidate: androidx.fragment.app.Fragment? = this
    while (candidate != null) {
        if (candidate is CastNavigator) return candidate
        candidate = candidate.parentFragment
    }
    return activity as? CastNavigator
}

fun Context.castDependencies(): CastDependencies {
    var candidate: Context = this
    while (true) {
        if (candidate is CastDependenciesOwner) return candidate.castDependencies
        val base = (candidate as? android.content.ContextWrapper)?.baseContext ?: break
        if (base === candidate) break
        candidate = base
    }
    return (applicationContext as? CastDependenciesOwner)?.castDependencies
        ?: error("Attach receiver UI to a CastDependenciesOwner host")
}
