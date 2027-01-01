package io.isles.files

import android.content.Context
import android.graphics.Bitmap
import android.media.ExifInterface
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File
import java.io.IOException

private val queue = Semaphore(2)
private val thumbnails = object : LruCache<Entry, Bitmap>(minOf(24 * 1024 * 1024, (Runtime.getRuntime().maxMemory() / 10).toInt())) {
    override fun sizeOf(key: Entry, value: Bitmap) = value.allocationByteCount
}

// Reuse a decoded preview only for the exact size and timestamp of the published
// SMB copy. A subsequent edit gets a different cache key on the next listing.
internal fun reuseThumbnail(source: Entry, copy: Entry) {
    thumbnails.get(source)?.let { thumbnails.put(copy, it) }
}

@Composable
fun remoteThumbnail(volume: NetworkVolume, entry: Entry, video: Boolean, enabled: Boolean): Bitmap? {
    val context = LocalContext.current.applicationContext
    var frame by remember(entry) { mutableStateOf(thumbnails.get(entry)) }
    LaunchedEffect(entry, volume, enabled) {
        if (!enabled || frame != null) return@LaunchedEffect
        delay(160)
        try {
            frame = withContext(Dispatchers.IO) {
                queue.withPermit {
                    thumbnails.get(entry) ?: run {
                        ensureActive()
                        val bitmap = if (video) videoFrame(volume, entry) { ensureActive() }
                            else photo(context, volume, entry)
                        ensureActive()
                        bitmap?.also { thumbnails.put(entry, it) }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Unsupported codecs and network errors leave the normal type icon available.
        }
    }
    return frame
}

private suspend fun photo(context: Context, volume: NetworkVolume, entry: Entry): Bitmap? {
    val job = currentCoroutineContext()
    val max = 24L * 1024 * 1024
    suspend fun decode(data: Any): Bitmap? {
        val request = ImageRequest.Builder(context).data(data).size(320, 320)
            .allowHardware(false).memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).build()
        return (context.imageLoader.execute(request) as? SuccessResult)?.drawable?.toBitmap()
    }

    if (entry.file.extension.lowercase() in setOf("jpg", "jpeg") && entry.size > 128 * 1024) {
        val embedded = try {
            volume.reader(entry.file).use { reader ->
                val header = ByteArray(128 * 1024)
                var n = 0
                while (n < header.size) {
                    job.ensureActive()
                    val read = reader.readAt(n.toLong(), header, n, header.size - n)
                    if (read <= 0) break
                    n += read
                }
                val exif = ExifInterface(header.inputStream(0, n))
                if (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) == 1) exif.thumbnail else null
            }
        } catch (_: IOException) { null }
        job.ensureActive()
        if (embedded != null) decode(embedded)?.let { return it }
    }
    if (entry.size > max) return null
    val temp = File.createTempFile("thumb-", ".tmp", context.cacheDir)
    try {
        temp.outputStream().use { output ->
            volume.read(entry.file, output) {
                job.ensureActive()
                if (output.channel.position() > max) throw IOException("图片过大")
            }
        }
        job.ensureActive()
        return decode(temp)
    } finally {
        temp.delete()
    }
}

private fun videoFrame(volume: NetworkVolume, entry: Entry, check: () -> Unit): Bitmap? {
    if (entry.size <= 0) return null
    return volume.reader(entry.file).use { reader ->
        val window = PreviewWindow(reader, entry.size, check)
        val source = object : MediaDataSource() {
            override fun getSize() = window.length
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
                try { window.readAt(position, buffer, offset, size) } catch (_: Exception) { -1 }
            override fun close() = Unit
        }
        val decoder = MediaMetadataRetriever()
        try {
            decoder.setDataSource(source)
            check()
            val mode = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            if (Build.VERSION.SDK_INT >= 27) {
                decoder.getScaledFrameAtTime(500_000L, mode, 360, 360)
                    ?: decoder.getScaledFrameAtTime(0L, mode, 360, 360)
            } else {
                val original = decoder.getFrameAtTime(0L, mode) ?: return@use null
                val scale = 360f / maxOf(original.width, original.height)
                Bitmap.createScaledBitmap(original, (original.width * scale).toInt().coerceAtLeast(1),
                    (original.height * scale).toInt().coerceAtLeast(1), true)
            }
        } finally {
            decoder.release()
            source.close()
        }
    }
}
