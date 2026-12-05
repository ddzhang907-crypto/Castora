package com.echo.xcast.api

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Protocol-neutral input. Key identities are USB usages; coordinates are image fractions. */
sealed interface RemoteInput {
    data class Key(val usage: Int, val pressed: Boolean) : RemoteInput
    data class Pointer(val action: Int, val x: Float, val y: Float) : RemoteInput
    data class Scroll(val horizontal: Boolean, val amount: Int) : RemoteInput
    data class Contact(val id: Int, val x: Float, val y: Float)
    data class Touch(val action: String, val changedId: Int, val contacts: List<Contact>) : RemoteInput
    data class Action(val name: String) : RemoteInput
}
data class RemoteInputCapabilities(val mode: String = "legacy", val maxContacts: Int = 1,
    val keyboard: Boolean = true, val mouse: Boolean = true, val actions: Set<String> = emptySet())
enum class RemoteInputPhase { WAITING, PAIRING, ACTIVE, CLOSED }
data class RemoteInputStatus(val phase: RemoteInputPhase, val message: String = "",
    val localFingerprint: String = "", val peerFingerprint: String = "")
interface RemoteInputLease : AutoCloseable {
    val valid: Boolean
    val capabilities: RemoteInputCapabilities get() = RemoteInputCapabilities()
    fun send(event: RemoteInput): Boolean
    override fun close()
}
interface RemoteInputRequest : AutoCloseable {
    val state: StateFlow<RemoteInputStatus>
    val lease: RemoteInputLease?
    fun confirmPairing(accepted: Boolean) = Unit
    override fun close()
}
interface RemoteInputPort {
    fun observeAvailability(target: ControlTarget): kotlinx.coroutines.flow.Flow<Boolean> = kotlinx.coroutines.flow.flowOf(available(target))
    fun available(target: ControlTarget): Boolean
    fun open(target: ControlTarget): RemoteInputLease?
    fun request(target: ControlTarget): RemoteInputRequest {
        val opened = open(target)
        return object : RemoteInputRequest {
            private val status = MutableStateFlow(RemoteInputStatus(if (opened == null) RemoteInputPhase.CLOSED else RemoteInputPhase.ACTIVE))
            override val state: StateFlow<RemoteInputStatus> = status
            override val lease get() = opened?.takeIf { it.valid }
            override fun close() { opened?.close(); status.value = RemoteInputStatus(RemoteInputPhase.CLOSED) }
        }
    }
    companion object { val NONE = object : RemoteInputPort {
        override fun available(target: ControlTarget) = false
        override fun open(target: ControlTarget): RemoteInputLease? = null
    } }
}
