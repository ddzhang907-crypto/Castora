package com.echo.xcast.sender

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import com.echo.xcast.sender.api.*
import kotlinx.coroutines.*

/** The foreground owner outlives screens; a killed process never replays an old cast intent. */
class MediaCastService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runtime get() = (application as SenderApplication).mediaRuntime
    private var wake: PowerManager.WakeLock? = null
    private var pendingOperations = 0
    private var started = false
    override fun onBind(intent: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel("sender-media", getString(R.string.sender_text_media_casting), NotificationManager.IMPORTANCE_LOW))
        startForeground(20, notification(null), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XCast:media").apply { setReferenceCounted(false) }
        scope.launch {
            runtime.controller.state.collect { state ->
                getSystemService(NotificationManager::class.java).notify(20, notification(state))
                if (state.active) {
                    if (wake?.isHeld != true) wake?.acquire(60 * 60 * 1000L)
                } else if (started && pendingOperations == 0) {
                    stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
                }
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) { stopSelf(); return START_NOT_STICKY }
        started = true
        if (intent.action == "stop" || intent.action == "play_pause") {
            scope.launch {
                val generation = intent.getLongExtra("generation", -1)
                if (intent.action == "stop") runtime.controller.stop(generation)
                else runtime.controller.playPause(generation)
            }
            return START_NOT_STICKY
        }
        val work = runtime.pending
        runtime.pending = null
        if (work == null) { if (!runtime.controller.state.value.active) stopSelf(); return START_NOT_STICKY }
        pendingOperations++
        scope.launch {
            try { work() } finally {
                pendingOperations--
                if (pendingOperations == 0 && !runtime.controller.state.value.active) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
            }
        }
        return START_NOT_STICKY
    }
    private fun notification(state: SenderSnapshot?): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, SenderActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, MediaCastService::class.java).setAction("stop")
            .putExtra("generation", state?.generation ?: -1), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, "sender-media").setSmallIcon(R.drawable.ic_cast_notification)
            .setContentTitle(state?.item?.title ?: getString(R.string.sender_text_preparing_cast)).setContentText(state?.device?.name ?: "XCast")
            .setContentIntent(open).setOngoing(true)
        if (state?.active == true && state.item?.kind != MediaKind.PHOTO &&
            (state.phase != CastPhase.PLAYING || state.remote?.canPause == true)) {
            val toggle = PendingIntent.getService(this, 2, Intent(this, MediaCastService::class.java).setAction("play_pause")
                .putExtra("generation", state.generation), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            builder.addAction(Notification.Action.Builder(null, if (state.phase == CastPhase.PLAYING) getString(R.string.sender_text_pause) else getString(R.string.sender_text_play), toggle).build())
        }
        return builder.addAction(Notification.Action.Builder(null, getString(R.string.sender_text_stop_casting), stop).build()).build()
    }
    override fun onDestroy() { scope.cancel(); wake?.let { if (it.isHeld) it.release() }; super.onDestroy() }
}
