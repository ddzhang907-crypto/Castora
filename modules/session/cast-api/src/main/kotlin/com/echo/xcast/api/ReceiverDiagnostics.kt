package com.echo.xcast.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class DiagnosticLossScope { VIDEO_RTP, TS_RTP, TCP }

data class DiagnosticFormat(val width: Int = 0, val height: Int = 0, val videoCodec: String? = null,
    val audioCodec: String? = null, val audioKnown: Boolean = false, val container: String? = null)

/** Resource-local, cumulative counters. A new epoch invalidates the previous rate baseline. */
data class TransportDiagnosticSample(val epoch: Long, val videoBytes: Long?, val lostPackets: Long?,
    val lossScope: DiagnosticLossScope, val sampledAtMs: Long? = null, val formatGeneration: Long = 0)

/** Read on the host's main thread. Workers publish scalars; no decoder/native object escapes. */
data class PlaybackDiagnosticSample(val mediaVersion: Long, val kind: MediaKind,
    val resource: MediaResourceId? = null, val format: DiagnosticFormat = DiagnosticFormat(),
    val presentationEpoch: Long = 0, val presentedFrames: Long? = null,
    val videoBytes: Long? = null)

data class SessionDiagnostics(val mediaVersion: Long, val kind: MediaKind, val format: DiagnosticFormat,
    val videoBitsPerSecond: Double? = null, val framesPerSecond: Double? = null,
    val lostPacketsPerSecond: Double? = null, val lossScope: DiagnosticLossScope? = null)

interface DiagnosticsSource {
    val snapshots: StateFlow<Map<SessionId, SessionDiagnostics>>
    companion object {
        val NONE = object : DiagnosticsSource {
            override val snapshots: StateFlow<Map<SessionId, SessionDiagnostics>> = MutableStateFlow(emptyMap())
        }
    }
}

/** Registration lifetime belongs to the producer. Closing an old handle cannot remove its replacement. */
interface DiagnosticsSink {
    val enabled: Boolean
    val enabledChanges: StateFlow<Boolean>
    fun transport(resource: MediaResourceId, read: () -> TransportDiagnosticSample?): AutoCloseable
    fun playback(sessionId: SessionId, read: () -> PlaybackDiagnosticSample?): AutoCloseable
    fun log(tag: String, message: () -> String)
    companion object {
        private val empty = AutoCloseable { }
        val NONE = object : DiagnosticsSink {
            override val enabled = false
            override val enabledChanges: StateFlow<Boolean> = MutableStateFlow(false)
            override fun transport(resource: MediaResourceId, read: () -> TransportDiagnosticSample?) = empty
            override fun playback(sessionId: SessionId, read: () -> PlaybackDiagnosticSample?) = empty
            override fun log(tag: String, message: () -> String) = Unit
        }
    }
}
