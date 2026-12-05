package com.echo.xcast.wire.transport

/** Single owner. No growth copies; only the completed AU is flattened into immutable storage. */
internal class VideoAssemblyBuffer {
    private val blocks = ArrayList<ByteArray>()
    private val free = ArrayDeque<ByteArray>()
    private var length = 0
    fun size() = length
    fun write(source: ByteArray, offset: Int, count: Int) {
        require(offset >= 0 && count >= 0 && offset <= source.size - count)
        require(count <= VideoRtp.MAX_AU - length)
        var read = offset
        var remaining = count
        while (remaining > 0) {
            val index = length / BLOCK_SIZE
            if (index == blocks.size) blocks += free.removeFirstOrNull() ?: ByteArray(BLOCK_SIZE)
            val within = length % BLOCK_SIZE
            val copied = minOf(remaining, BLOCK_SIZE - within)
            source.copyInto(blocks[index], within, read, read + copied)
            length += copied; read += copied; remaining -= copied
        }
    }
    fun toByteArray(): ByteArray = ByteArray(length).also { result ->
        var offset = 0
        for (block in blocks) {
            val copied = minOf(BLOCK_SIZE, length - offset)
            block.copyInto(result, offset, 0, copied)
            offset += copied
        }
    }
    fun reset() {
        for (block in blocks) if (free.size < MAX_FREE_BLOCKS) free.addLast(block)
        blocks.clear(); length = 0
    }
    fun close() { blocks.clear(); free.clear(); length = 0 }
    private companion object {
        const val BLOCK_SIZE = 16 * 1024
        const val MAX_FREE_BLOCKS = 32
    }
}
