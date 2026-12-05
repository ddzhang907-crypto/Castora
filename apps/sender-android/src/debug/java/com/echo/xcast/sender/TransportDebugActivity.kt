package com.echo.xcast.sender

import android.app.Activity
import android.os.Bundle

/** DUMP-protected laboratory overrides; absent from release. Applied to the next session. */
class TransportDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        getSharedPreferences("transport_experiments", MODE_PRIVATE).edit()
            .putInt("opusFrameUs", intent.getIntExtra("opusFrameUs", 10_000).let { if (it == 5_000) it else 10_000 })
            .putBoolean("aac", intent.getBooleanExtra("aac", false))
            .putBoolean("aimd", intent.getBooleanExtra("aimd", false))
            .putInt("repairMode", intent.getIntExtra("repairMode", 2).coerceIn(0, 2))
            .putBoolean("noFec", intent.getBooleanExtra("noFec", false)).apply()
        finish()
    }
}
