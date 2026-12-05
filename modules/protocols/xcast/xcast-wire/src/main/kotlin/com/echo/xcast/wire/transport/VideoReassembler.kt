package com.echo.xcast.wire.transport

import com.echo.xcast.wire.adaptive.TransportBudget
import com.echo.xcast.wire.adaptive.TransportWindow
import com.echo.xcast.wire.adaptive.VideoLatencyBudget

import java.util.TreeMap

data class VideoAccessUnit(val bytes: ByteArray, val timestamp: Long, val keyFrame: Boolean, val receivedUs: Long,
    val admissionDeadlineUs: Long? = null)

/** Single IO owner. In-order packets take the allocation-free path; deadlines never slide. */
class VideoReassembler(private val ssrc: Long, private val loss: () -> Unit, private val output: (VideoAccessUnit) -> Unit) {
    var mime: String = "video/avc"
        set(value) { require(received == 0L && value in listOf("video/avc", "video/hevc")); field = value }
    private fun parameterStart(packet: VideoPacketView) = packet.payloadSize >= 4 &&
        if (mime == "video/hevc") (packet.payloadByte(0).toInt() ushr 1) and 63 == 32
        else packet.payloadByte(0).toInt() and 0x9f == 7
    private data class Packet(val value: VideoRtp, val atUs: Long, val reordered: Boolean)
    private val packets = TreeMap<Long, Packet>()
    private val packetTimestamps = HashMap<Long, Int>()
    private var next: Long? = null
    private var anchor = 0L
    private var gapAt: Long? = null
    private var queuedBytes = 0
    private var timestamp: Long? = null
    private var firstUs = 0L
    private var damaged = false
    private var fragmented = false
    private var fragmentHeader = 0
    private var keyFrame = false
    private var vcl = false
    private val au = VideoAssemblyBuffer()
    var recoveryEnabled = false
    var fastStart = false
    var adaptiveTransport = false
    var transportBudget = TransportBudget.NORMAL
    private var assemblyDeadline = 0L
    private var admissionDeadline = 0L
    private var graceUsed = false
    private var recoveryAu = false
    private var frameBudget = TransportBudget.NORMAL
    private val retired = LongArray(64) { Long.MIN_VALUE }
    private var retiredCursor = 0
    private var hasRetired = false
    private val assemblyTimes = TransportWindow()
    var latePackets = 0L
        private set
    var graceFrames = 0L
        private set
    fun assemblyP95Us(nowUs: Long) = assemblyTimes.percentile(nowUs, 95)
    var nack: ((List<Int>) -> Unit)? = null
    private var recoveryDeadline: Long? = null
    private var recoveryTimestamp: Long? = null
    private val requested = LongArray(8192) { Long.MIN_VALUE }
    private val requestedAt = LongArray(8192)
    private var reorderUs = 20_000L
    private var repairRttUs = 20_000L
    fun decoded() { if (timestamp == null) recoveryDeadline = null }
    fun queueAgeUs(nowUs: Long): Long = minOf(firstUs.takeIf { timestamp != null } ?: nowUs,
        packets.values.firstOrNull()?.atUs ?: nowUs).let { (nowUs - it).coerceAtLeast(0) }
    var received = 0L
        private set
    var delivered = 0L
        private set
    var deliveredBytes = 0L
        private set
    var reorderedPackets = 0L
        private set
    var duplicateBufferedPackets = 0L
        private set
    var pastSequencePackets = 0L
        private set
    var unrecoveredPackets = 0L
        private set
    var losses = 0L
        private set
    var lastLoss = "none"
        private set
    private var processingUs = 0L
    var expired = 0L
        private set
    var gaps = 0L
        private set

    fun receive(data: ByteArray, size: Int, nowUs: Long) {
        val packet = VideoRtp.parseView(data, size) ?: return
        receive(packet, nowUs)
    }

    fun receive(packet: VideoPacketView, nowUs: Long) {
        if (packet.ssrc != ssrc || packet.payloadType != (if (mime == "video/hevc") 100 else 96)) return
        received++
        val sequence = if (next == null && packets.isEmpty()) packet.sequence.toLong()
            else unwrapRtp(packet.sequence.toLong(), anchor, 16)
        if (requested[(sequence and 8191).toInt()] == sequence) {
            val repairUs = nowUs - requestedAt[(sequence and 8191).toInt()]
            repairRttUs = (repairRttUs * 3 + repairUs) / 4
            reorderUs = maxOf(reorderUs, repairUs + 10_000).coerceAtMost(50_000)
        }
        if (next?.let { sequence < it } == true) { pastSequencePackets++; return }
        if (packets.containsKey(sequence)) { duplicateBufferedPackets++; return }
        if (next?.let { sequence - it > 8192 } == true) return
        anchor = maxOf(anchor, sequence)
        if (next == null && fastStart && packets.isEmpty() && parameterStart(packet)) next = sequence
        // The common in-order path needs no tree entry, boxed timestamp counts or
        // transient Packet wrapper. Gaps and reordering retain the bounded slow path.
        if (next == sequence && packets.isEmpty()) {
            next = sequence + 1; gapAt = null; processingUs = nowUs
            consume(packet, nowUs, nowUs)
            expire(nowUs)
            return
        }
        packets[sequence] = Packet(packet.retain(), nowUs, next?.let { sequence > it } == true); queuedBytes += 12 + packet.payloadSize
        packetTimestamps[packet.timestamp] = (packetTimestamps[packet.timestamp] ?: 0) + 1
        if (queuedBytes + au.size() > 8 * 1024 * 1024 || packets.size > 8192 ||
            packetTimestamps.size + (if (timestamp != null && timestamp !in packetTimestamps) 1 else 0) >
                (if (adaptiveTransport) VideoLatencyBudget.maxFrames(true) else 4)) {
            lose(); packets.clear(); packetTimestamps.clear(); queuedBytes = 0; next = sequence + 1; return
        }
        // Our packetizer starts an IDR with SPS. This valid AU boundary can start immediately;
        // a continuation FU or arbitrary mid-AU packet still needs bounded reorder probation.
        if (next == null && fastStart && packets.firstKey() == sequence &&
            parameterStart(packet)) next = sequence
        if (next == null && nowUs - packets.values.minOf { it.atUs } < 20_000) return
        drain(nowUs)
    }

    fun tick(nowUs: Long) { drain(nowUs) }
    fun close() { packets.clear(); packetTimestamps.clear(); queuedBytes = 0; au.close() }

    private fun drain(nowUs: Long) {
        processingUs = nowUs
        if (next == null && packets.isNotEmpty()) {
            if (nowUs - packets.values.minOf { it.atUs } < 20_000) return
            next = packets.firstKey()
        }
        while (packets.isNotEmpty()) {
            val expected = next ?: break
            val item = packets.remove(expected)
            if (item == null) {
                val began = gapAt ?: nowUs.also { gapAt = it }
                // A known recovery AU already owns a fixed negotiated deadline. Give its
                // one repair enough time for 50ms RTT plus bounded jitter, without relaxing
                // ordinary-frame latency or extending the AU's original deadline.
                if (adaptiveTransport && nowUs - began >= 5_000) grantGrace()
                val remaining = if (timestamp != null) (auDeadline() - began).coerceAtLeast(0) else transportBudget.assemblyUs
                // The AU already owns the latency allowance. A separate 20/40ms gap timer
                // must not destroy it while a once-requested repair can still arrive.
                val gapLimit = if (adaptiveTransport) remaining
                    else if (recoveryEnabled && recoveryDeadline != null) maxOf(reorderUs, 100_000) else reorderUs
                if (nowUs - began in 5_000 until gapLimit - 5_000 && nack != null &&
                    (timestamp == null || nowUs + repairRttUs + 5_000 < auDeadline())) {
                    val missing = (expected until minOf(packets.firstKey(), expected + 64)).filter {
                        requested[(it and 8191).toInt()] != it
                    }
                    if (missing.isNotEmpty()) {
                        missing.forEach { requested[(it and 8191).toInt()] = it; requestedAt[(it and 8191).toInt()] = nowUs }
                        nack?.invoke(missing.map { (it and 65535).toInt() })
                    }
                }
                if (nowUs - began < gapLimit) break
                if (nack != null) reorderUs = (reorderUs + 10_000).coerceAtMost(50_000)
                // If the missing packet was a FU start, the buffered continuation identifies
                // the damaged AU. Retire it here instead of counting another missing_fu_start.
                if (adaptiveTransport && timestamp == null) {
                    val following = packets.firstEntry().value
                    val p = following.value
                    val continuation = if (mime == "video/hevc") p.payloadSize > 3 &&
                        (p.payloadByte(0).toInt() ushr 1) and 63 == 49 && p.payloadByte(2).toInt() and 128 == 0
                    else p.payloadSize > 2 && p.payloadByte(0).toInt() and 31 == 28 && p.payloadByte(1).toInt() and 128 == 0
                    if (continuation) reset(p.timestamp, following.atUs)
                }
                unrecoveredPackets += packets.firstKey() - expected
                lose("sequence_gap"); next = packets.firstKey(); gapAt = null
                continue
            }
            if (item.reordered) reorderedPackets++
            queuedBytes -= 12 + item.value.payload.size
            val remaining = requireNotNull(packetTimestamps[item.value.timestamp]) - 1
            if (remaining == 0) packetTimestamps.remove(item.value.timestamp) else packetTimestamps[item.value.timestamp] = remaining
            next = expected + 1; gapAt = null
            consume(item.value, item.atUs, nowUs)
        }
        expire(nowUs)
    }

    private fun consume(packet: VideoPacketView, receivedUs: Long, nowUs: Long) {
        if (adaptiveTransport && hasRetired && retired.contains(packet.timestamp)) { latePackets++; return }
        if (timestamp != packet.timestamp) {
            if (timestamp != null) lose("missing_marker")
            reset(packet.timestamp, receivedUs)
        }
        val header = packet.payloadByte(0).toInt() and 255
        val type = if (mime == "video/hevc") (header ushr 1) and 63 else header and 31
        // SPS preceding IDR is part of the same AU. Never slide this deadline on later fragments.
        val idrStart = if (mime == "video/hevc") type in 16..21 || type in 32..34 ||
            type == 49 && packet.payloadSize > 2 && (packet.payloadByte(2).toInt() and 63) in 16..21 ||
            type == 48 && hevcRecoveryAggregate(packet)
        else type in 5..8 || type == 28 && packet.payloadSize > 1 && packet.payloadByte(1).toInt() and 31 == 5
        if (idrStart) recoveryAu = true
        if (recoveryEnabled && idrStart && recoveryDeadline == null && recoveryTimestamp != packet.timestamp) {
            recoveryTimestamp = packet.timestamp; recoveryDeadline = firstUs + VideoLatencyBudget.recoveryUs(adaptiveTransport)
        }
        if (nowUs >= auDeadline()) grantGrace()
        if (nowUs >= auDeadline()) { lose("au_expired"); return }
        if (header and 128 != 0) { lose(); return }
        if (mime == "video/hevc") { if (!consumeHevc(packet, type, header)) return } else when (type) {
            in 1..23 -> {
                if (fragmented) { lose("interrupted_fu"); return }
                append(START_CODE); append(packet.data, packet.payloadOffset, packet.payloadSize)
                keyFrame = keyFrame || type == 5; vcl = vcl || type in 1..5
            }
            28 -> {
                if (packet.payloadSize <= 2) { lose("short_fu"); return }
                val flags = packet.payloadByte(1).toInt() and 255
                val nal = flags and 31
                val start = flags and 128 != 0
                val end = flags and 64 != 0
                if (flags and 32 != 0 || nal !in 1..23 || start && end) { lose("invalid_fu_flags"); return }
                val restored = (header and 0xe0) or nal
                if (start) {
                    if (fragmented) { lose("duplicate_fu_start"); return }
                    fragmented = true; fragmentHeader = restored
                    append(byteArrayOf(0, 0, 0, 1, restored.toByte()))
                    keyFrame = keyFrame || nal == 5; vcl = vcl || nal in 1..5
                } else if (!fragmented || restored != fragmentHeader) { lose("missing_fu_start"); return }
                append(packet.data, packet.payloadOffset + 2, packet.payloadSize - 2)
                if (end) fragmented = false
            }
            else -> { lose(); return }
        }
        if (packet.marker) {
            if (fragmented) lose("missing_fu_end")
            // Parameter/SEI-only access units carry no picture or prediction dependency.
            if (!damaged && vcl) {
                delivered++
                deliveredBytes += au.size()
                if (adaptiveTransport && !keyFrame) assemblyTimes.add(nowUs, (nowUs - firstUs).coerceAtLeast(0))
                output(VideoAccessUnit(au.toByteArray(), packet.timestamp, keyFrame, firstUs,
                    if (adaptiveTransport) if (keyFrame) auDeadline() else admissionDeadline else null))
            }
            reset(null, 0)
        }
    }

    private fun hevcRecoveryAggregate(packet: VideoPacketView): Boolean {
        var offset = 2
        var recovery = false
        var count = 0
        while (offset + 2 <= packet.payloadSize) {
            val size = ((packet.payloadByte(offset).toInt() and 255) shl 8) or (packet.payloadByte(offset + 1).toInt() and 255)
            offset += 2
            if (size < 2 || size > packet.payloadSize - offset) return false
            val kind = (packet.payloadByte(offset).toInt() ushr 1) and 63
            recovery = recovery || kind in 16..21 || kind in 32..34
            offset += size; count++
        }
        return recovery && count >= 2 && offset == packet.payloadSize
    }

    private fun consumeHevc(packet: VideoPacketView, type: Int, header: Int): Boolean {
        if (packet.payloadSize < 2 || header and 1 != 0 || packet.payloadByte(1).toInt() and 0xf8 != 0 ||
            packet.payloadByte(1).toInt() and 7 == 0) { lose("invalid_hevc_header"); return false }
        fun nal(offset: Int, length: Int): Boolean {
            if (length < 2) return false
            val first = packet.payloadByte(offset).toInt() and 255
            val second = packet.payloadByte(offset + 1).toInt() and 255
            val kind = (first ushr 1) and 63
            if (first and 0x81 != 0 || second and 0xf8 != 0 || second and 7 == 0 || kind > 47) return false
            // Closed-GOP senders do not need leading pictures; never decode RASL after random access.
            if (kind !in 6..9) {
                append(START_CODE); append(packet.data, packet.payloadOffset + offset, length)
                vcl = vcl || kind <= 31; keyFrame = keyFrame || kind in 16..21
            }
            return true
        }
        when (type) {
            in 0..47 -> if (fragmented || !nal(0, packet.payloadSize)) { lose("invalid_hevc_nal"); return false }
            48 -> {
                if (fragmented) { lose("interrupted_fu"); return false }
                var offset = 2; var count = 0
                while (offset < packet.payloadSize) {
                    if (packet.payloadSize - offset < 2) { lose("short_hevc_ap"); return false }
                    val length = ((packet.payloadByte(offset).toInt() and 255) shl 8) or (packet.payloadByte(offset + 1).toInt() and 255)
                    offset += 2
                    if (length > packet.payloadSize - offset || !nal(offset, length)) { lose("invalid_hevc_ap"); return false }
                    offset += length; count++
                }
                if (count < 2) { lose("short_hevc_ap"); return false }
            }
            49 -> {
                if (packet.payloadSize <= 3) { lose("short_fu"); return false }
                val flags = packet.payloadByte(2).toInt() and 255
                val kind = flags and 63; val start = flags and 128 != 0; val end = flags and 64 != 0
                val restored = ((kind shl 1) shl 8) or (packet.payloadByte(1).toInt() and 255)
                if (kind > 47 || start && end) { lose("invalid_fu_flags"); return false }
                if (start) {
                    if (fragmented) { lose("duplicate_fu_start"); return false }
                    fragmented = true; fragmentHeader = restored
                    if (kind !in 6..9) {
                        append(byteArrayOf(0, 0, 0, 1, (restored ushr 8).toByte(), restored.toByte()))
                        keyFrame = keyFrame || kind in 16..21; vcl = vcl || kind <= 31
                    }
                } else if (!fragmented || restored != fragmentHeader) { lose("missing_fu_start"); return false }
                if (kind !in 6..9) append(packet.data, packet.payloadOffset + 3, packet.payloadSize - 3)
                if (end) fragmented = false
            }
            else -> { lose("unsupported_hevc_packet"); return false }
        }
        return true
    }

    private fun append(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size - offset) {
        if (damaged) return
        if (au.size() + count > VideoRtp.MAX_AU) { lose(); return }
        au.write(bytes, offset, count)
    }
    private fun lose(reason: String = "malformed_nal") {
        if (!damaged) {
            losses++; lastLoss = "$reason(ageUs=${processingUs - firstUs},budgetUs=${auDeadline() - firstUs},key=$keyFrame)"
            if (reason == "au_expired") expired++
            if (reason == "sequence_gap") gaps++
            if (adaptiveTransport) timestamp?.let {
                retired[retiredCursor] = it; retiredCursor = (retiredCursor + 1) % retired.size; hasRetired = true
            }
            loss()
        }
        damaged = true; au.reset(); fragmented = false
        if (!adaptiveTransport) recoveryDeadline = null
    }
    private fun auDeadline() = if (!adaptiveTransport) recoveryDeadline ?: (firstUs + VideoLatencyBudget.NORMAL_ASSEMBLY_US)
        else if (recoveryAu) recoveryDeadline ?: assemblyDeadline else assemblyDeadline
    private fun grantGrace() {
        if (!adaptiveTransport || timestamp == null || recoveryAu || graceUsed || damaged) return
        graceUsed = true
        // One fixed grace, shared with the sample deadline. Later profile changes and
        // arriving fragments cannot keep extending the same access unit.
        val extended = firstUs + frameBudget.repairUs
        if (extended > assemblyDeadline) {
            assemblyDeadline = extended
            admissionDeadline = maxOf(admissionDeadline, firstUs + frameBudget.receiverUs)
            graceFrames++
        }
    }
    private fun expire(nowUs: Long) {
        if (timestamp == null || nowUs < auDeadline()) return
        grantGrace()
        if (nowUs >= auDeadline()) { lose("au_expired"); reset(null, 0) }
    }
    private fun reset(time: Long?, atUs: Long) {
        timestamp = time; firstUs = atUs; damaged = false; fragmented = false; keyFrame = false; vcl = false
        frameBudget = transportBudget
        assemblyDeadline = atUs + frameBudget.assemblyUs; graceUsed = false; recoveryAu = false
        admissionDeadline = atUs + transportBudget.receiverUs
        // Assembly protection belongs to one AU. A completed AU must not leave an expired
        // deadline on a later IDR while playback feedback is pending. VideoSampleQueue owns
        // the independent, fixed decoder recovery window; retries still cannot extend either.
        if (!adaptiveTransport && time == null || adaptiveTransport && recoveryDeadline?.let { processingUs >= it } == true)
            recoveryDeadline = null
        au.reset()
    }
    companion object { private val START_CODE = byteArrayOf(0, 0, 0, 1) }
}
