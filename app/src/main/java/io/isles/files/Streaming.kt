package io.isles.files

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

private val videoTypes = setOf("mp4","mov","avi","mkv","webm","flv","3gp","m4v","ts","mpeg","mpg")
fun isVideo(file: File) = file.extension.lowercase() in videoTypes

data class Rendition(val title: String, val entry: Entry)

fun versionsOf(entry: Entry, siblings: List<Entry>): List<Rendition> {
    val options = mutableListOf(Rendition("原画", entry))
    for (height in listOf(720, 480, 360)) {
        val fileName = "${entry.name}.isles-${height}p.mp4"
        val variant = siblings.firstOrNull { !it.folder && it.file.parentFile == entry.file.parentFile &&
            it.name.equals(fileName, true) && it.size > 0 }
        if (variant != null) options += Rendition("${height}p", variant)
    }
    return options
}

class Playback(val volume: NetworkVolume, val entry: Entry, siblings: List<Entry>) {
    val options = versionsOf(entry, siblings)
    var choice = 0
    var position = 0L
    var playing = true
    var slow = false
}

// This is a bounded sliding cache. It never fills the gap between the old and new seek position.
class StreamCursor(reader: RemoteReader, private val length: Long, start: Long, limit: Long = -1L,
                   buffered: Boolean = false) {
    private val window = if (length >= 0 && !buffered) PreviewWindow(reader, length, {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
    }, Long.MAX_VALUE) else null
    private val raw = reader
    private var pos = start
    var remaining = when {
        length < 0 -> limit
        start > length -> throw java.io.EOFException("超出视频长度")
        limit < 0 -> length - start
        else -> minOf(limit, length - start)
    }
        private set

    fun read(buffer: ByteArray, offset: Int, size: Int): Int {
        if (size == 0) return 0
        if (remaining == 0L) return -1
        val count = if (remaining < 0) size else minOf(remaining, size.toLong()).toInt()
        val n = window?.readAt(pos, buffer, offset, count) ?: raw.readAt(pos, buffer, offset, count)
        if (n <= 0) return -1
        pos += n
        if (remaining >= 0) remaining -= n
        return n
    }
}

// Count payload returned by the file protocol, including speculative reads.
// Decoder consumption and the player's paused load intervals are separate.
internal class VideoInput(private val volume: NetworkVolume, private val item: Entry) : Closeable {
    private val davVersion = DavVersion(item.size)
    private val received = AtomicLong()
    val totalBytes get() = received.get()
    val length = item.size
    @Volatile var channels = 1
        private set
    private val smb = if (volume is SmbVolume && length > 0)
        SmbVideo(length,{ volume.videoReader(item.file,length,item) { channels = it } }) { received.addAndGet(it.toLong()) } else null
    val buffered get() = smb != null

    fun range(start: Long, limit: Long): RemoteReader {
        smb?.let { return it.range(start,limit) }
        val source = if (volume is DavVolume) volume.versionedReader(item.file, davVersion) else volume.reader(item.file)
        return object : RemoteReader by source {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int =
                source.readAt(pos,dest,offset,count).also { if (it > 0) received.addAndGet(it.toLong()) }
        }
    }
    override fun close() { smb?.close() }
}

@UnstableApi
internal class RemoteDataSource(private val input: VideoInput) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var reader: RemoteReader? = null
    private var cursor: StreamCursor? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        try {
            val handle = input.range(dataSpec.position,dataSpec.length)
            reader = handle
            val stream = StreamCursor(handle,input.length,dataSpec.position,dataSpec.length,input.buffered)
            cursor = stream
            uri = dataSpec.uri
            transferStarted(dataSpec)
            return stream.remaining
        } catch (e: Exception) {
            runCatching { close() }
            throw IOException("远程视频读取失败", e)
        }
    }

    override fun getUri(): Uri? = uri
    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = try {
            cursor?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
        } catch (e: Exception) {
            throw IOException("分段读取失败", e)
        }
        if (n > 0) bytesTransferred(n)
        return n
    }

    override fun close() {
        val handle = reader
        reader = null
        val opened = cursor != null
        cursor = null
        uri = null
        try { handle?.close() }
        catch (e: Exception) { throw IOException("关闭视频连接失败", e) }
        finally { if (opened) transferEnded() }
    }
}
