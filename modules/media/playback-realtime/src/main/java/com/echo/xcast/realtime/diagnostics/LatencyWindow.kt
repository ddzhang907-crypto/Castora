package com.echo.xcast.realtime.diagnostics

/** Bounded rolling samples; only the rate-limited diagnostic snapshot allocates/sorts. */
internal class LatencyWindow(private val capacity: Int = 512) {
    private val samples = LongArray(capacity)
    private var cursor = 0
    private var size = 0
    fun add(us: Long) {
        if (us < 0) return
        samples[cursor] = us; cursor = (cursor + 1) % capacity
        size = minOf(size + 1, capacity)
    }
    fun summary(): String {
        if (size == 0) return "unknown"
        val sorted = samples.copyOf(size).apply { sort() }
        fun percentile(p: Int) = sorted[((size * p + 99) / 100 - 1).coerceAtLeast(0)]
        return "n=$size,p50=${percentile(50)},p95=${percentile(95)},p99=${percentile(99)},max=${sorted.last()}"
    }
}

/** Codec PTS is an identity only; it never schedules immediate output or compares remote clocks. */
internal class VideoLatencyTrace {
    private val pts = LongArray(256) { Long.MIN_VALUE }
    private val arrival = LongArray(256)
    private val submitted = LongArray(256)
    private val released = LongArray(256)
    private val decoded = BooleanArray(256)
    private val decodedAt = LongArray(256)
    private val keyFrames = BooleanArray(256)
    private var lastKeyFrame: LongArray? = null
    var decodedFrames = 0L
        private set
    var presentedFrames = 0L
        private set
    private var cursor = 0
    val queue = LatencyWindow()
    val codec = LatencyWindow()
    val surface = LatencyWindow()
    val receiver = LatencyWindow()
    val callback = LatencyWindow()
    private var invalidRenderTimestamps = 0L
    private var lastRenderedUs = 0L
    private var maximumRenderGapUs = 0L
    fun submit(key: Long, receivedUs: Long, nowUs: Long, keyFrame: Boolean = false) {
        if (receivedUs <= 0) return
        queue.add(nowUs - receivedUs)
        val i = cursor; cursor = (cursor + 1) % pts.size
        pts[i] = key; arrival[i] = receivedUs; submitted[i] = nowUs; released[i] = 0; decoded[i] = false
        decodedAt[i] = 0; keyFrames[i] = keyFrame
    }
    fun output(key: Long, nowUs: Long) {
        val i = pts.indexOf(key)
        if (i >= 0 && !decoded[i]) {
            codec.add(nowUs - submitted[i]); decoded[i] = true; decodedAt[i] = nowUs; decodedFrames++
        }
    }
    fun release(key: Long, nowUs: Long, render: Boolean) {
        val i = pts.indexOf(key)
        if (i >= 0) { if (render) released[i] = nowUs else pts[i] = Long.MIN_VALUE }
    }
    fun rendered(key: Long, actualUs: Long, callbackUs: Long): Boolean {
        val i = pts.indexOf(key)
        if (i >= 0 && released[i] > 0) {
            presentedFrames++
            if (lastRenderedUs > 0) maximumRenderGapUs = maxOf(maximumRenderGapUs, callbackUs - lastRenderedUs)
            lastRenderedUs = callbackUs
            callback.add(callbackUs - arrival[i])
            if (keyFrames[i]) lastKeyFrame = longArrayOf(key, submitted[i] - arrival[i],
                if (decoded[i]) decodedAt[i] - submitted[i] else -1,
                callbackUs - released[i], callbackUs - arrival[i])
            // A callback may report the Surface timestamp before actual display (for example
            // when releaseOutputBuffer(true) inherited a future PTS). Reject future reports;
            // valid reports and callback receipt still cannot measure physical screen latency.
            if (actualUs in released[i]..callbackUs) {
                surface.add(actualUs - released[i]); receiver.add(actualUs - arrival[i])
            } else invalidRenderTimestamps++
            pts[i] = Long.MIN_VALUE
            return true
        }
        return false
    }
    fun decodeQueueAgeUs(nowUs: Long): Long {
        var oldest = nowUs
        var pending = 0
        for (i in pts.indices) if (pts[i] != Long.MIN_VALUE && !decoded[i]) { oldest = minOf(oldest, submitted[i]); pending++ }
        // Hardware may retain its final picture on a static screen. One retained picture is not a growing queue.
        return if (pending >= 3) (nowUs - oldest).coerceAtLeast(0) else 0
    }
    fun reset() { pts.fill(Long.MIN_VALUE); decodedFrames = 0; presentedFrames = 0; lastKeyFrame = null }
    fun summary() = "queueUs=[${queue.summary()}] codecUs=[${codec.summary()}] " +
        "surfaceUs=[${surface.summary()}] receiverUs=[${receiver.summary()}] " +
        "receiverToCallbackUs=[${callback.summary()}] invalidRenderTimestamps=$invalidRenderTimestamps maxRenderCallbackGapUs=$maximumRenderGapUs " +
        "lastKeyFrame=[${lastKeyFrame?.let { "ptsUs=${it[0]},queueUs=${it[1]},codecUs=${it[2]},releaseToCallbackUs=${it[3]},receiverToCallbackUs=${it[4]}" } ?: "unknown"}]"
}
