package com.echo.xcast.wire.transport

import com.echo.xcast.wire.ReceivePressure

/** Single processing owner. Averages describe a report window; peaks remain diagnostic only. */
class IngressStatistics {
    private var count = 0L
    private var timestamped = 0L
    private var kernel = 0L
    private var application = 0L
    private var drops = 0L
    private var lastDrops = 0L
    var kernelPeakUs = 0L; private set
    var applicationPeakUs = 0L; private set
    var totalDrops = 0L; private set
    fun packet(arrivalUs: Long, readUs: Long, processedUs: Long, cumulativeDrops: Long, accurate: Boolean) {
        val kernelWait = if (accurate) (readUs - arrivalUs).coerceAtLeast(0) else 0L
        val appWait = (processedUs - readUs).coerceAtLeast(0)
        count++; if (accurate) timestamped++
        kernel += kernelWait; application += appWait
        kernelPeakUs = maxOf(kernelPeakUs, kernelWait); applicationPeakUs = maxOf(applicationPeakUs, appWait)
        val delta = (cumulativeDrops - lastDrops) and 0xffff_ffffL
        drops += delta; totalDrops += delta; lastDrops = cumulativeDrops
    }
    fun snapshot() = ReceivePressure(kernel / count.coerceAtLeast(1), application / count.coerceAtLeast(1),
        drops.coerceAtMost(0xffff_ffffL), count > 0 && count == timestamped)
    fun reported() { count = 0; timestamped = 0; kernel = 0; application = 0; drops = 0 }
    fun resetPeaks() { kernelPeakUs = 0; applicationPeakUs = 0 }
}
