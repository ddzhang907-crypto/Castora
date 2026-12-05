package com.echo.xcast.common

/** Process-wide optional diagnostics installed by the Android application. */
object CastLog {
    @Volatile var destination: EventLogSink? = null
}

enum class LogSeverity { INFO, WARN, ERROR }

fun interface EventLogSink : LogSink {
    fun record(level: LogSeverity, tag: String, message: String, error: Throwable?)
    override fun write(tag: String, message: String, error: Throwable?) =
        record(if (error == null) LogSeverity.INFO else LogSeverity.WARN, tag, message, error)
}

fun LogSink.record(level: LogSeverity, tag: String, message: String, error: Throwable? = null) {
    if (this is EventLogSink) record(level, tag, message, error) else write(tag, message, error)
}

/** Evaluated on the existing statistics tick with a monotonically accumulated anomaly count. */
class TransportFaultWindow(private val intervalUs: Long = 30_000_000L) {
    private var observed = 0L
    private var active = false
    private var lastChange = 0L
    private var lastReport = 0L
    private var published = 0L

    fun sample(nowUs: Long, total: Long): String? {
        if (total < observed) reset()
        if (total > observed) {
            observed = total
            lastChange = nowUs
            if (!active) {
                active = true
                lastReport = nowUs
                published = total
                return "first"
            }
        }
        if (!active) return null
        if (nowUs - lastChange >= intervalUs) {
            active = false
            published = total
            return "recovered"
        }
        if (total > published && nowUs - lastReport >= intervalUs) {
            published = total
            lastReport = nowUs
            return "ongoing"
        }
        return null
    }

    fun reset() {
        observed = 0
        published = 0
        active = false
    }
}
