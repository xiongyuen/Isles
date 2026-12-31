package io.isles.files

import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.*

private val photoTypes = setOf("jpg","jpeg","png","gif","webp","heif","heic","bmp","avif","dng")
internal fun Entry.isPhoto() = !folder && !reparse && file.extension.lowercase() in photoTypes

internal class Gallery(selected: Entry, siblings: List<Entry>, val volume: NetworkVolume?,
                       acrossFolders: Boolean = false) {
    val items = siblings.filter { it.isPhoto() && (acrossFolders || it.file.parentFile == selected.file.parentFile) }
        .distinctBy { it.file }
        .takeIf { selected in it } ?: listOf(selected)
    var position = items.indexOf(selected)
}

// An EXIF hit needs one short read. On a miss retain that prefix and
// pipeline disjoint offsets into one ordered, bounded output stream.
internal suspend fun readPhoto(reader: RemoteReader, size: Long, parallel: Boolean, output: OutputStream,
                               preview: ((ByteArray) -> Boolean)? = null,
                               progress: (Long) -> Unit = {}, fullImage: Boolean = false): Boolean = coroutineScope {
    require(size > 0)
    suspend fun block(start: Long, n: Int): ByteArray {
        val data = ByteArray(n)
        var used = 0
        while (used < n) {
            currentCoroutineContext().ensureActive()
            val got = reader.readAt(start+used,data,used,n-used)
            if (got <= 0) throw IOException("图片读取不完整，请刷新后重试")
            used += got
        }
        return data
    }
    var next = 0L
    if (preview != null && !fullImage) {
        val head = block(0,minOf(65536L,size).toInt())
        currentCoroutineContext().ensureActive()
        if (preview(head)) return@coroutineScope true
        output.write(head)
        next = head.size.toLong()
    }
    val pending = java.util.ArrayDeque<Deferred<ByteArray>>()
    var done = next
    while (done < size) {
        currentCoroutineContext().ensureActive()
        while (pending.size < (if (parallel) 4 else 1) && next < size) {
            val pos = next
            // Full-screen viewing needs the rest even when a thumbnail exists.
            // Read the first data blocks concurrently with the EXIF header.
            val firstHeader = pos == 0L && preview != null
            val n = minOf(size-pos, if (firstHeader) 65536L else 256L*1024).toInt()
            next += n
            pending.add(async(Dispatchers.IO) { block(pos,n) })
        }
        val bytes = pending.removeFirst().await()
        currentCoroutineContext().ensureActive()
        if (done == 0L && fullImage) preview?.invoke(bytes)
        output.write(bytes)
        done += bytes.size
        progress(done)
    }
    false
}
