package com.echo.xcast.common.android

import android.util.Log
import com.echo.xcast.common.CastLog
import com.echo.xcast.common.EventLogSink
import com.echo.xcast.common.LogSeverity

object AndroidLogSink : EventLogSink {
    override fun record(level: LogSeverity, tag: String, message: String, error: Throwable?) {
        val sink = CastLog.destination
        if (sink != null) {
            sink.record(level, tag, message, error)
            return
        }
        when (level) {
            LogSeverity.INFO -> Log.i(tag, message, error)
            LogSeverity.WARN -> Log.w(tag, message, error)
            LogSeverity.ERROR -> Log.e(tag, message, error)
        }
    }

    fun i(tag: String, message: String) = record(LogSeverity.INFO, tag, message, null)
    fun w(tag: String, message: String, error: Throwable? = null) = record(LogSeverity.WARN, tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = record(LogSeverity.ERROR, tag, message, error)
}
