package com.echo.xcast.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@JvmInline value class StartupId(val value: String)

enum class RenderInputKind { URL, SAMPLES, CONTAINER, IMAGE, MANAGED }

/** A preparation hint is not playable media and contains no invented URL or codec format. */
data class RenderPreparationHint(val input: RenderInputKind, val kind: MediaKind = MediaKind.UNKNOWN,
    val networkHandle: Long? = null, val delivery: SampleDelivery = SampleDelivery.IMMEDIATE,
    val backendKey: String? = null)

/** prepare is nonblocking. create on the same factory/id consumes its preparation exactly once. */
interface RenderPreparation {
    val state: StateFlow<PreparationState> get() = readyPreparation
    fun close()
    fun closeWhenReleased(released: () -> Unit) { try { close() } finally { released() } }
}

enum class PreparationState { PREPARING, READY, FAILED, CLOSED }
private val readyPreparation: StateFlow<PreparationState> = MutableStateFlow(PreparationState.READY)

/** Unloaded, silent resource. adopt transfers ownership exactly once. */
interface IdleRenderPreparation : RenderPreparation {
    fun adopt(sessionId: SessionId): RenderPreparation
}

data class StartupPolicy(val totalTimeoutMs: Long = 45_000,
    val firstOutputTimeoutMs: Long = 15_000, val disconnectTimeoutMs: Long = 2_000) {
    init { require(totalTimeoutMs > 0 && firstOutputTimeoutMs > 0 && disconnectTimeoutMs > 0) }
}

/** All times use the receiver's System.nanoTime/CLOCK_MONOTONIC domain, in milliseconds. */
data class StartupRequest(val id: StartupId, val startedAtMs: Long, val hint: RenderPreparationHint,
    val startKind: String, val connectedAtMs: Long = startedAtMs,
    /** Optional protocol budget. Retries retain this request and its original start time. */
    val timeoutPolicy: StartupPolicy? = null)

enum class StartupPhase { NEGOTIATING, WAITING_OUTPUT, WAITING_VISIBILITY }
enum class StartupMilestone { TRANSPORT_READY, PROTOCOL_READY, FIRST_DATA, FORMAT_READY, DECODER_READY, SURFACE_READY }
enum class OutputKind { VIDEO, IMAGE, AUDIO }
enum class OutputObservation { CODEC, MEDIA3, TEXTURE, IMAGE_DRAW, AUDIO_SINK, GL_OUTPUT }

data class CastStartup(val id: StartupId, val sessionId: SessionId, val owner: SessionOwner,
    val sourceLabel: String, val startedAtMs: Long, val phase: StartupPhase = StartupPhase.NEGOTIATING,
    val showPreparation: Boolean = true, val expectedMediaVersion: Long = 0, val mediaKind: MediaKind = MediaKind.UNKNOWN)

/** Also addresses a protocol connection that has not produced a CastSession yet. */
data class DisconnectTarget(val sessionId: SessionId, val owner: SessionOwner, val startupId: StartupId? = null,
    val session: CastSession? = null)
