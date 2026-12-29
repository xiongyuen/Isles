package io.isles.files

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

// Only private staging files use this writer. A caller may advance the durable
// resume offset only after all slices have been acknowledged and flushed.
internal class ParallelSmbSink(
    private val main: SyncSink,
    private val current: () -> Boolean,
    private val connect: () -> SyncSink
) : SyncSink {
    private val workers = Executors.newFixedThreadPool(4) { task ->
        Thread(task,"SMB-upload").apply { isDaemon = true }
    }
    private val sinks = mutableListOf(main)
    private var attempted = false
    private var closed = false
    internal val count get() = sinks.size

    // Never abandon a submitted write, even if another range failed or the
    // user cancelled. Otherwise a late response could race rename or cleanup.
    private fun <T> finish(tasks: List<Future<T>>): List<T> {
        val result = mutableListOf<T>()
        var failure: Exception? = null
        var interrupted = false
        for (task in tasks) {
            while (true) {
                try { result.add(task.get()); break }
                catch (_: InterruptedException) { interrupted = true }
                catch (e: ExecutionException) {
                    if (failure == null) failure = IOException("SMB 分段写入失败，未发布文件",e.cause)
                    break
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        failure?.let { throw it }
        if (interrupted) throw InterruptedIOException()
        return result
    }

    override fun write(pos: Long, bytes: ByteArray, count: Int) {
        check(!closed && current()) { "组网连接已变化，请重新传输" }
        if (sinks.size == 1) {
            val start = System.nanoTime()
            main.write(pos,bytes,count)
            val elapsed = (System.nanoTime() - start) / 1_000_000
            if (!attempted && count >= 128 * 1024 && elapsed >= 30) {
                attempted = true
                val extras = if (elapsed >= 80) 3 else 1
                val opened = java.util.concurrent.ConcurrentLinkedQueue<SyncSink>()
                try {
                    finish(List(extras) {
                        workers.submit(Callable {
                            try { opened.add(connect()) } catch (_: Exception) { false }
                        })
                    })
                } finally { sinks.addAll(opened) }
            }
            return
        }
        if (count < 128 * 1024) return main.write(pos,bytes,count)
        val width = (count + sinks.size - 1) / sinks.size
        finish(sinks.mapIndexed { index,sink ->
            val offset = index * width
            val n = minOf(width,count - offset)
            workers.submit(Callable {
                check(current()) { "组网配置已变化" }
                val chunk = if (offset == 0) bytes else bytes.copyOfRange(offset,offset + n)
                sink.write(pos + offset,chunk,n)
            })
        })
    }

    override fun flush() {
        check(!closed && current())
        if (sinks.size == 1) main.flush()
        else finish(sinks.map { sink -> workers.submit(Callable { sink.flush() }) })
    }

    override fun close() {
        if (closed) return
        closed = true
        try { finish(sinks.map { sink -> workers.submit(Callable { sink.close() }) }) }
        finally { workers.shutdown() }
    }
}
