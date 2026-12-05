package com.echo.xcast.render

import com.echo.xcast.api.AudioFocusLease
import com.echo.xcast.api.AudioFocusPort

interface AudioFocusDriver {
    var changed: (Boolean) -> Unit
    fun update(needed: Boolean, retry: Boolean): Boolean
}

/** Shared across every backend. All calls, including driver notifications, are serialized. */
class RenderAudioFocus(private val driver: AudioFocusDriver) : AudioFocusPort {
    private val clients = linkedSetOf<Client>()
    private var allowed = false
    private var needed = false
    init { driver.changed = { allowed = it; publish() } }
    override fun register(changed: (Boolean) -> Unit): AudioFocusLease = Client(changed).also { clients.add(it) }
    private fun refresh(retry: Boolean) {
        val next = clients.any { it.needed }
        if (next != needed || retry) {
            needed = next
            allowed = driver.update(needed, retry)
        }
        publish()
    }
    private fun publish() = clients.toList().forEach { it.publish(allowed && it.needed) }
    private inner class Client(val changed: (Boolean) -> Unit) : AudioFocusLease {
        var needed = false
        private var closed = false
        private var lastAllowed = false
        fun publish(value: Boolean) {
            if (lastAllowed == value) return
            lastAllowed = value
            changed(value)
        }
        override fun update(needed: Boolean, retry: Boolean) {
            if (closed || (this.needed == needed && !retry)) return
            this.needed = needed
            refresh(retry)
        }
        override fun close() {
            if (closed) return
            closed = true
            clients.remove(this)
            publish(false)
            refresh(false)
        }
    }
}
