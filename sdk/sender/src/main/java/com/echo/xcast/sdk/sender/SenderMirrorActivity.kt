package com.echo.xcast.sdk.sender

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import com.echo.xcast.sender.R

/** Optional stock mirror picker. Host apps can build the same flow with XCastSender. */
class SenderMirrorActivity : Activity() {
    private var discovery: AutoCloseable? = null
    private var observer: AutoCloseable? = null
    private var devices = emptyList<MirrorTarget>()
    private var selected: String? = null
    private var pending: MirrorTarget? = null
    private var problem: DiscoveryIssue? = null
    private lateinit var list: ListView
    private lateinit var message: TextView
    private lateinit var start: Button
    private lateinit var stop: Button

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setContentView(R.layout.xcast_sender_mirror)
        list = findViewById(R.id.xcast_sender_devices)
        message = findViewById(R.id.xcast_sender_status)
        start = findViewById(R.id.xcast_sender_start)
        stop = findViewById(R.id.xcast_sender_stop)
        selected = state?.getString("selected")
        pending = state?.getStringArray("target")?.let { MirrorTarget(it[0], it[1], it[2], it[3].toInt()) }
        list.setOnItemClickListener { _, _, index, _ -> selected = devices[index].id; render() }
        start.setOnClickListener {
            val target = devices.firstOrNull { it.id == selected } ?: return@setOnClickListener
            pending = target
            render()
            startActivityForResult(XCastSender.captureIntent(this), CAPTURE)
        }
        stop.setOnClickListener { XCastSender.stop(this) }
        findViewById<Button>(R.id.xcast_sender_refresh).setOnClickListener {
            if (problem == DiscoveryIssue.PERMISSION_REQUIRED && Build.VERSION.SDK_INT >= 37)
                requestPermissions(arrayOf("android.permission.ACCESS_LOCAL_NETWORK"), NETWORK)
            else discover()
        }
    }
    override fun onStart() {
        super.onStart()
        observer = XCastSender.observe { render() }
        discover()
    }
    private fun discover() {
        discovery?.close()
        discovery = XCastSender.discover(this) { targets, issue ->
            devices = targets
            problem = issue
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_single_choice, targets.map { it.name })
            val index = targets.indexOfFirst { it.id == selected }
            if (index >= 0) list.setItemChecked(index, true)
            render()
        }
    }
    private fun render() {
        val current = XCastSender.current()
        val active = current.phase in setOf(MirrorPhase.CONNECTING, MirrorPhase.WAITING_FOR_DISPLAY, MirrorPhase.PRESENTING)
        start.isEnabled = pending == null && devices.any { it.id == selected } && (!active || selected != current.deviceId)
        stop.visibility = if (active) View.VISIBLE else View.GONE
        val instruction = when {
            current.phase == MirrorPhase.PRESENTING -> R.string.xcast_sender_displaying
            current.phase == MirrorPhase.WAITING_FOR_DISPLAY -> R.string.xcast_sender_waiting
            current.phase == MirrorPhase.CONNECTING -> R.string.xcast_sender_mirror_preparing
            current.phase == MirrorPhase.FAILED -> R.string.xcast_sender_mirror_failed
            problem == DiscoveryIssue.PERMISSION_REQUIRED -> R.string.xcast_sender_permission
            problem != null || devices.isEmpty() -> R.string.xcast_sender_same_network
            selected != null && devices.any { it.id == selected } -> R.string.xcast_sender_ready
            else -> R.string.xcast_sender_select_hint
        }
        message.setText(instruction)
    }
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == CAPTURE) {
            val target = pending
            pending = null
            if (target != null) XCastSender.start(this, target, resultCode, data)
            render()
        }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == NETWORK) discover()
    }
    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString("selected", selected)
        pending?.let { out.putStringArray("target", arrayOf(it.id, it.name, it.address, it.port.toString())) }
    }
    override fun onStop() {
        discovery?.close(); discovery = null
        observer?.close(); observer = null
        super.onStop()
    }
    private companion object { const val CAPTURE = 1; const val NETWORK = 2 }
}
