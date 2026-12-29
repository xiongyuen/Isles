package io.isles.files

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

// One bounded pool for a progressive player, including seeks and additional channels.
// Only positional SMB reads run concurrently. The decoder consumes them in order.
internal class SmbVideo(
    private val length: Long,
    open: () -> RemoteReader,
    private val received: (Int) -> Unit = {}
) : Closeable {
    private val source = lazy(open)
    private val lifetime = ReentrantReadWriteLock()
    private val workers = ThreadPoolExecutor(DEPTH,MAX_JOBS,10,TimeUnit.SECONDS,
        ArrayBlockingQueue(MAX_JOBS + 1), { job -> Thread(job,"SMB-video").apply { isDaemon = true } })
        .apply { allowCoreThreadTimeOut(true) }
    private var current: Range? = null

    @Synchronized fun range(start: Long, limit: Long = -1): RemoteReader {
        check(!workers.isShutdown)
        require(start in 0..length)
        current?.close()
        val end = if (limit < 0) length else start + minOf(limit,length - start)
        return Range(start,end).also { current = it }
    }

    @Synchronized override fun close() {
        if (workers.isShutdown) return
        current?.close()
        current = null
        // Never block the main thread or close a handle under an in-flight SMB read.
        workers.execute {
            lifetime.write { if (source.isInitialized()) runCatching { source.value.close() } }
        }
        workers.shutdown()
    }

    fun closeAndWait() {
        close()
        if (!workers.awaitTermination(40,TimeUnit.SECONDS)) throw IOException("等待 SMB 读取结束超时")
    }

    // Each Media3 open owns a new range. Probing an MP4 header or its tail must
    // not start a full window of speculative reads or download the seek gap.
    private inner class Range(private val start: Long, private val end: Long) : RemoteReader {
        private val jobs = ArrayDeque<FutureTask<ByteArray>>()
        private var scheduled = start
        private var position = start
        private var used = 0
        @Volatile private var closed = false

        private fun ensureOpen() {
            if (closed || Thread.currentThread().isInterrupted) throw InterruptedIOException("已停止读取视频")
        }

        private fun load(offset: Long, size: Int): ByteArray = lifetime.read {
            ensureOpen()
            val handle = source.value
            val bytes = ByteArray(size)
            var n = 0
            while (n < size) {
                ensureOpen()
                val count = handle.readAt(offset + n,bytes,n,size - n)
                if (count <= 0) throw EOFException("视频内容不完整，请刷新目录")
                received(count)
                n += count
            }
            bytes
        }

        @Synchronized private fun next(pos: Long): FutureTask<ByteArray> {
            ensureOpen()
            check(pos == position)
            val streams = if (source.isInitialized()) source.value as? ParallelVideoReader else null
            val parallel = streams?.parallel == true
            if (parallel && workers.corePoolSize < MAX_JOBS) workers.corePoolSize = MAX_JOBS
            val depth = when {
                position - start < PROBE -> 1
                position - start < PROBE + BLOCK -> 3
                streams?.warming == true -> 3
                parallel -> MAX_JOBS
                else -> DEPTH
            }
            // With multiple streams fit one request into a virtual receive
            // window. Keep the same byte budget when switching mid-range.
            val block = if (parallel) BLOCK / 2 else BLOCK
            while (jobs.size < depth && scheduled < end) {
                val offset = scheduled
                val size = minOf(if (offset == start) PROBE else block,end - offset).toInt()
                if (scheduled - position + used + size > DEPTH * BLOCK) break
                val job = FutureTask { load(offset,size) }
                workers.execute(job)
                jobs.addLast(job)
                scheduled += size
            }
            return jobs.first
        }

        override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
            require(pos >= start && offset >= 0 && count >= 0 && count <= dest.size - offset)
            if (count == 0) return 0
            if (pos >= end) return -1
            val block = try { next(pos).get() }
            catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            } catch (_: CancellationException) {
                throw InterruptedIOException()
            } catch (e: ExecutionException) {
                throw (e.cause as? IOException ?: IOException("SMB 视频读取失败",e.cause))
            }
            return synchronized(this) {
                ensureOpen()
                val n = minOf(count,block.size - used)
                block.copyInto(dest,offset,used,used + n)
                used += n
                position += n
                if (used == block.size) {
                    jobs.removeFirst()
                    used = 0
                }
                n
            }
        }

        @Synchronized override fun close() {
            if (closed) return
            closed = true
            // SMBJ shares its session with other operations. Do not interrupt the
            // transport. Discard old responses and skip all unsent work instead.
            for (job in jobs) {
                job.cancel(false)
                workers.remove(job)
            }
            jobs.clear()
        }
    }

    private companion object {
        const val PROBE = 64L * 1024
        const val BLOCK = 256L * 1024
        const val DEPTH = 8
        const val MAX_JOBS = 12
    }
}
