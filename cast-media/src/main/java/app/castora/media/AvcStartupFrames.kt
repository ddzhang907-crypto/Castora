package app.castora.media

/** Holds one decodable prefix while the playback surface is being created. Decoder thread only. */
internal class AvcStartupFrames {
    private data class Frame(val bytes: ByteArray, val pts: Long)
    private val frames = ArrayDeque<Frame>()
    private var size = 0
    private var missingTail = false
    val isEmpty get() = frames.isEmpty()

    fun offer(bytes: ByteArray, pts: Long) {
        if (hasAvcIdr(bytes)) clear() else if (frames.isEmpty() || missingTail) return
        if (frames.size >= 60 || bytes.size > 4_194_304 - size) {
            missingTail = true
            return
        }
        frames.addLast(Frame(bytes, pts))
        size += bytes.size
    }

    /** False means frames were dropped after this prefix, so resume at the next IDR. */
    fun drain(consume: (ByteArray, Long) -> Unit): Boolean {
        val complete = !missingTail
        while (frames.isNotEmpty()) {
            val frame = frames.removeFirst()
            consume(frame.bytes, frame.pts)
        }
        clear()
        return complete
    }

    fun clear() {
        frames.clear()
        size = 0
        missingTail = false
    }
}

internal fun hasAvcIdr(bytes: ByteArray): Boolean =
    (2 until bytes.lastIndex).any { i ->
        bytes[i] == 1.toByte() && bytes[i - 1] == 0.toByte() && bytes[i - 2] == 0.toByte() &&
            (bytes[i + 1].toInt() and 31) == 5
    }
