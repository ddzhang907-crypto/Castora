package com.echo.xcast.webcast.api

import com.echo.xcast.api.MediaResourceId
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel

const val WEBCAST_BACKEND = "webcast-webrtc-v1"

data class WebcastIdentity(val sessionId: String, val generation: Int) {
    init { require(sessionId.isNotBlank() && generation > 0) }
}

sealed interface WebcastSignal {
    data class Offer(val sdp: String) : WebcastSignal
    data class Answer(val sdp: String) : WebcastSignal
    data class Ice(val candidate: String?, val mid: String?, val line: Int?) : WebcastSignal
    data class Status(val playing: Boolean) : WebcastSignal
    data class End(val reason: String) : WebcastSignal
}

interface WebcastLease : AutoCloseable {
    val identity: WebcastIdentity
    val incoming: ReceiveChannel<WebcastSignal>
    fun send(signal: WebcastSignal): Boolean
    override fun close()
}

fun interface WebcastResolver { fun acquire(resource: MediaResourceId): WebcastLease? }

/** Independent bounded signaling resources; retired native peers still count against capacity. */
class WebcastStreams(val maxSessions: Int = 9) : WebcastResolver {
    init { require(maxSessions in 1..9) }
    private val entries = mutableMapOf<MediaResourceId, Entry>()
    val occupied: Int get() = synchronized(this) { entries.size }
    val busy: Boolean get() = occupied >= maxSessions

    @Synchronized fun register(identity: WebcastIdentity, send: (WebcastSignal) -> Boolean,
        released: () -> Unit): Registration {
        val resource = MediaResourceId("webcast:${identity.sessionId}:${identity.generation}")
        check(resource !in entries) { "Duplicate webcast resource" }
        check(entries.size < maxSessions) { "Webcast resource capacity reached" }
        return Entry(resource, identity, send, released).also { entries[resource] = it }.registration
    }

    @Synchronized override fun acquire(resource: MediaResourceId): WebcastLease? {
        val entry = entries[resource]?.takeUnless { it.revoked || it.acquired } ?: return null
        entry.acquired = true
        return entry.lease
    }

    interface Registration : AutoCloseable {
        val resource: MediaResourceId
        fun offer(signal: WebcastSignal): Boolean
        override fun close()
    }

    private inner class Entry(val resource: MediaResourceId, val identity: WebcastIdentity,
        val outbound: (WebcastSignal) -> Boolean, val released: () -> Unit) {
        val queue = Channel<WebcastSignal>(130)
        var acquired = false
        var revoked = false
        var retired = false
        val registration = object : Registration {
            override val resource get() = this@Entry.resource
            override fun offer(signal: WebcastSignal) = synchronized(this@WebcastStreams) {
                !revoked && !retired && queue.trySend(signal).isSuccess
            }
            override fun close() {
                val notify = synchronized(this@WebcastStreams) {
                    revoked = true; queue.close()
                    if (!acquired) retire() else false
                }
                if (notify) released()
            }
        }
        val lease = object : WebcastLease {
            override val identity get() = this@Entry.identity
            override val incoming get() = queue
            override fun send(signal: WebcastSignal): Boolean {
                val allowed = synchronized(this@WebcastStreams) { !retired && !revoked }
                return allowed && outbound(signal)
            }
            override fun close() {
                val notify = synchronized(this@WebcastStreams) { retire() }
                if (notify) released()
            }
        }
        fun retire(): Boolean {
            if (retired) return false
            retired = true; revoked = true; queue.cancel(); entries.remove(resource, this)
            return true
        }
    }
}
