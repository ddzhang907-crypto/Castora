package com.echo.xcast.webrtc

/** SDK-independent snapshots: seconds in cumulative SDK counters, milliseconds in diagnostic output. */
internal data class RtcStatsPoint(val id: String, val type: String, val timestampUs: Double, val values: Map<String, Any>)

/** Diagnostics only. Neither the actor nor the renderer waits for these measurements. */
internal class ReceiverStats {
    private var previous = emptyMap<String, RtcStatsPoint>()

    fun selectedPair(points: List<RtcStatsPoint>): Map<String, Any>? {
        val transport = points.firstOrNull { it.type == "transport" && it.values["selectedCandidatePairId"] is String } ?: return null
        val pair = points.firstOrNull { it.id == transport.values["selectedCandidatePairId"] } ?: return null
        val local = points.firstOrNull { it.id == pair.values["localCandidateId"] } ?: return null
        val remote = points.firstOrNull { it.id == pair.values["remoteCandidateId"] } ?: return null
        fun address(point: RtcStatsPoint) = (point.values["address"] ?: point.values["ip"]) as? String
        // Export in sender orientation; Chrome may redact its local candidate's address.
        return mapOf("pairId" to pair.id, "protocol" to (remote.values["protocol"] ?: return null),
            "localAddress" to (address(remote) ?: return null), "localPort" to (remote.values["port"] ?: return null),
            "remoteAddress" to (address(local) ?: return null), "remotePort" to (local.values["port"] ?: return null))
    }

    fun sample(points: List<RtcStatsPoint>): List<Map<String, Any?>> {
        val result = points.filter { it.type == "inbound-rtp" || it.type == "media-playout" }.map { point ->
            val old = previous[point.id]
            val intervalMs = old?.let { (point.timestampUs - it.timestampUs) / 1000.0 }
                ?.takeIf { it > 0 && it <= 5000 }
            fun number(key: String) = (point.values[key] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }
            fun delta(key: String): Double? {
                if (intervalMs == null) return null
                val before = (old.values[key] as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 } ?: return null
                return number(key)?.minus(before)?.takeIf { it >= 0 }
            }
            fun average(total: String, count: String): Double? {
                val duration = delta(total) ?: return null
                val emitted = delta(count)?.takeIf { it > 0 } ?: return null
                return duration * 1000 / emitted
            }
            linkedMapOf<String, Any?>(
                "id" to point.id, "kind" to point.values["kind"], "type" to point.type,
                "width" to number("frameWidth"), "height" to number("frameHeight"),
                "decodeMs" to average("totalDecodeTime", "framesDecoded"),
                "jitterBufferMs" to average("jitterBufferDelay", "jitterBufferEmittedCount"),
                "jitterBufferTargetMs" to average("jitterBufferTargetDelay", "jitterBufferEmittedCount"),
                "jitterBufferMinimumMs" to average("jitterBufferMinimumDelay", "jitterBufferEmittedCount"),
                "networkJitterMs" to number("jitter")?.times(1000),
                "decodedFps" to delta("framesDecoded")?.let { it * 1000 / intervalMs!! },
                "droppedFrames" to delta("framesDropped"), "lostPackets" to delta("packetsLost"),
                "freezeCount" to delta("freezeCount"), "freezeMs" to delta("totalFreezesDuration")?.times(1000),
                "concealedSamples" to delta("concealedSamples"), "concealmentEvents" to delta("concealmentEvents"),
                "removedSamplesForAcceleration" to delta("removedSamplesForAcceleration"),
                "insertedSamplesForDeceleration" to delta("insertedSamplesForDeceleration"),
                "synthesizedAudioMs" to delta("synthesizedSamplesDuration")?.times(1000),
                "playoutMs" to average("totalPlayoutDelay", "totalSamplesCount"),
            )
        }
        previous = points.associateBy { it.id }
        return result
    }
}
