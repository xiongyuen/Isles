package io.isles.files

import java.io.EOFException
import kotlin.concurrent.thread

// Reuse SmbVideo's bounded offset queue. A slow virtual TCP stream can only
// carry a small amount of data per RTT even with many SMB requests pending.
internal class ParallelVideoReader(
    private val primary: RemoteReader,
    private val current: () -> Boolean,
    private val report: (Int) -> Unit,
    private val connect: (alive: () -> Boolean) -> RemoteReader
) : RemoteReader {
    private class Channel(val reader: RemoteReader) { var busy = 0 }
    private val channels = mutableListOf(Channel(primary))
    private var started = false
    @Volatile private var closed = false
    private var pending = 0
    val warming get() = synchronized(this) { pending > 0 && channels.size == 1 }
    val parallel get() = synchronized(this) { channels.size > 1 }

    @Synchronized private fun expand(delayMs: Long, count: Int) {
        if (closed || started || !current()) return
        // A single slow probe is enough. Never delay the first frame for logins.
        val probe = count <= 65536
        if (delayMs < (if (probe) 15 else 65)) return
        started = true
        pending = when {
            delayMs >= (if (probe) 100 else 400) -> 5
            delayMs >= (if (probe) 45 else 150) -> 3
            else -> 1
        }
        repeat(pending) {
            thread(isDaemon = true, name = "SMB-video-connect") {
                val extra = try { if (closed) null else connect { !closed && current() } }
                    catch (_: Exception) { null }
                val accepted = synchronized(this) {
                    pending--
                    if (extra != null && !closed && current()) {
                        channels.add(Channel(extra))
                        report(channels.size)
                        true
                    } else false
                }
                if (!accepted) runCatching { extra?.close() }
            }
        }
    }

    override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
        val channel = synchronized(this) {
            check(!closed)
            channels.minBy { it.busy }.also { it.busy++ }
        }
        try {
            if (channel.reader === primary) {
                val start = System.nanoTime()
                val n = primary.readAt(pos,dest,offset,count)
                if (n > 0) expand((System.nanoTime() - start) / 1_000_000,n)
                return n
            }
            try {
                check(current())
                val n = channel.reader.readAt(pos,dest,offset,count)
                if (n <= 0) throw EOFException()
                return n
            } catch (_: Exception) {
                // Retry this exact range on the normal, reconnectable SMB reader.
                val removed = synchronized(this) {
                    channels.remove(channel).also { if (it) report(channels.size) }
                }
                if (removed) runCatching { channel.reader.close() }
                return primary.readAt(pos,dest,offset,count)
            }
        } finally {
            synchronized(this) { channel.busy-- }
        }
    }

    override fun close() {
        val extras = synchronized(this) {
            if (closed) return
            closed = true
            channels.drop(1).also { channels.clear() }
        }
        extras.forEach { runCatching { it.reader.close() } }
        primary.close()
    }
}
