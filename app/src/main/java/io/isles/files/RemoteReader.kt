package io.isles.files

import java.io.Closeable
import java.io.IOException

interface RemoteReader : Closeable {
    fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int
}

// Coalesce small decoder reads. Keep the header and recent blocks in memory while seeking.
class PreviewWindow(
    private val reader: RemoteReader,
    val length: Long,
    private val check: () -> Unit,
    private val budget: Long = 12L * 1024 * 1024
) {
    private val blockSize = 256 * 1024
    private val blocks = LinkedHashMap<Long, ByteArray>(6, 0.75f, true)
    private var transferred = 0L

    @Synchronized
    fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
        check()
        require(pos >= 0 && offset >= 0 && count >= 0 && count <= dest.size - offset)
        if (count == 0) return 0
        if (pos >= length) return -1
        val start = pos - pos % blockSize
        val block = blocks.getOrPut(start) {
            val size = minOf(blockSize.toLong(), length - start).toInt()
            if (transferred + size > budget) throw IOException("超出缩略图读取限额")
            val bytes = ByteArray(size)
            var n = 0
            while (n < size) {
                check()
                val received = reader.readAt(start + n, bytes, n, size - n)
                if (received <= 0) throw IOException("远程文件读取不完整")
                n += received
                transferred += received
            }
            if (blocks.size >= 4) blocks.remove(blocks.keys.first())
            bytes
        }
        val index = (pos - start).toInt()
        val copied = minOf(count, block.size - index)
        block.copyInto(dest, offset, index, index + copied)
        return copied
    }
}
