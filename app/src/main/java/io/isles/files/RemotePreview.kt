package io.isles.files

import android.content.Context
import android.graphics.Bitmap
import androidx.exifinterface.media.ExifInterface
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.security.MessageDigest
import java.io.File
import java.io.IOException

private val queue = Semaphore(4)
private val videoQueue = Semaphore(2)
private val thumbnails = object : LruCache<Entry, Bitmap>(minOf(24 * 1024 * 1024, (Runtime.getRuntime().maxMemory() / 10).toInt())) {
    override fun sizeOf(key: Entry, value: Bitmap) = value.allocationByteCount
}

// Reuse a decoded preview only for the exact size and timestamp of the published
// SMB copy. A subsequent edit gets a different cache key on the next listing.
internal fun cachedThumbnail(entry: Entry) = thumbnails.get(entry)

internal fun reuseThumbnail(source: Entry, copy: Entry) {
    thumbnails.get(source)?.let { thumbnails.put(copy, it) }
}

@Composable
fun remoteThumbnail(volume: NetworkVolume, entry: Entry, video: Boolean, enabled: Boolean): Bitmap? {
    val context = LocalContext.current.applicationContext
    var frame by remember(entry) { mutableStateOf(thumbnails.get(entry)) }
    LaunchedEffect(entry, volume, enabled) {
        if (!enabled || frame != null) return@LaunchedEffect
        delay(if (volume is SmbVolume && !video) 75 else 160)
        try {
            frame = withContext(Dispatchers.IO) {
                (if (video) videoQueue else queue).withPermit {
                    thumbnails.get(entry) ?: run {
                        ensureActive()
                        val bitmap = if (video) videoFrame(volume, entry) { ensureActive() }
                            else loadPicture(context, volume, entry, true)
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

// Keys contain the random volume root, never an account or address.
// Full downloads for thumbnails can be reused immediately by the viewer.
private val photoLocks = Array(64) { Mutex() }
private val trimLock = Any()
private const val MIB = 1024L * 1024

private val pictureSession = java.util.UUID.randomUUID().toString()

internal fun clearStalePictures(context: Context) = synchronized(trimLock) {
    File(context.cacheDir, "pictures").listFiles()?.filter {
        it.isFile && !it.name.startsWith(pictureSession) && it.extension in setOf("tmp","image")
    }?.forEach { it.delete() }
}

// Decoding a malformed thumbnail must never allocate at the original resolution.
private fun embeddedPreview(header: ByteArray): Bitmap? = runCatching {
    val exif = ExifInterface(header.inputStream())
    val data = exif.thumbnail ?: return null
    val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeByteArray(data,0,data.size,options)
    if (options.outWidth !in 1..1024 || options.outHeight !in 1..1024) return null
    val bitmap = android.graphics.BitmapFactory.decodeByteArray(data,0,data.size) ?: return null
    val transform = android.graphics.Matrix()
    when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,1)) {
        2 -> transform.setScale(-1f,1f)
        3 -> transform.setRotate(180f)
        4 -> transform.setScale(1f,-1f)
        5 -> { transform.setRotate(90f); transform.postScale(-1f,1f) }
        6 -> transform.setRotate(90f)
        7 -> { transform.setRotate(-90f); transform.postScale(-1f,1f) }
        8 -> transform.setRotate(-90f)
        else -> return bitmap
    }
    Bitmap.createBitmap(bitmap,0,0,bitmap.width,bitmap.height,transform,true)
}.getOrNull()

private fun trimPictures(dir: File, keep: File) = synchronized(trimLock) {
    var bytes = keep.length()
    val oldest = System.currentTimeMillis() - 86400000L
    // Read each timestamp once. Sorting by File.lastModified() itself performed
    // two storage calls for every comparison on large photo collections.
    val images = dir.listFiles().orEmpty().asSequence()
        .filter { it != keep && it.extension == "image" }
        .map { it to it.lastModified() }.sortedByDescending { it.second }
    for ((file, modified) in images) {
        val length = file.length()
        if (bytes + length > 96*MIB || modified < oldest) file.delete()
        else bytes += length
    }
}

internal suspend fun loadPicture(context: Context, volume: NetworkVolume?, entry: Entry,
                                 tile: Boolean, onPreview: (Bitmap) -> Unit = {}, progress: (Long) -> Unit = {}): Bitmap? {
    val edge = if (tile) 320 else if (Runtime.getRuntime().maxMemory() < 256*MIB) 1600 else 2560
    suspend fun decode(data: Any): Bitmap? {
        val request = ImageRequest.Builder(context).data(data).size(edge,edge)
            .scale(coil.size.Scale.FIT).allowHardware(false).memoryCachePolicy(CachePolicy.DISABLED)
            .diskCachePolicy(CachePolicy.DISABLED).build()
        return (context.imageLoader.execute(request) as? SuccessResult)?.drawable?.toBitmap()
    }
    if (volume == null) return decode(LocalFiles(android.os.Environment.getExternalStorageDirectory()).verifyRecent(entry))
    require(volume.owns(entry.file) && entry.isPhoto())
    val limit = if (tile) 24*MIB else 128*MIB
    val dir = File(context.cacheDir,"pictures")
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("图片缓存不可用")
    val key = MessageDigest.getInstance("SHA-256").digest(entry.toString().toByteArray())
        .joinToString("") { "%02x".format(it) }
    val saved = File(dir,"$pictureSession-$key.image")
    return photoLocks[entry.hashCode() and 63].withLock {
        if (entry.modified > 0 && entry.size > 0 && saved.isFile && saved.length() == entry.size) {
            saved.setLastModified(System.currentTimeMillis())
            decode(saved)?.let { return@withLock it }
            saved.delete()
        }
        val size = entry.size
        val jpeg = (tile || cachedThumbnail(entry) == null) && size > 65536 && entry.file.extension.lowercase() in setOf("jpg","jpeg")
        if ((!jpeg || !tile) && size > limit) throw IOException("图片过大，请用其他应用打开")
        val temp = File.createTempFile("$pictureSession-", ".tmp",dir)
        val job = currentCoroutineContext()
        var embedded: Bitmap? = null
        try {
            temp.outputStream().use { output ->
                if (size <= 0) {
                    volume.read(entry.file,output) {
                        job.ensureActive()
                        progress(output.channel.position())
                        if (output.channel.position() > limit) throw IOException("图片过大")
                    }
                } else {
                    val reader = when (volume) {
                        is SmbVolume -> volume.photoReader(entry.file)
                        is DavVolume -> volume.photoReader(entry.file)
                        else -> volume.reader(entry.file)
                    }
                    reader.use {
                        val preview: ((ByteArray) -> Boolean)? = if (!jpeg) null else { header ->
                            embedded = embeddedPreview(header)
                            embedded?.let { thumbnails.put(entry,it); onPreview(it) }
                            if (embedded == null && size > limit) throw IOException("图片过大")
                            tile && embedded != null
                        }
                        readPhoto(it,size,volume is SmbVolume,output,preview,progress,fullImage = !tile)
                    }
                }
            }
            job.ensureActive()
            if (tile && embedded != null) return@withLock embedded
            val result = decode(temp)
            if (result != null && size in 1..(48*MIB) && entry.modified > 0 && temp.renameTo(saved))
                trimPictures(dir,saved)
            result
        } finally { temp.delete() }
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
