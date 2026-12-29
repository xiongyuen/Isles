package io.isles.files

import java.io.*
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class SmbVideoTest {
    private val probe = 64 * 1024
    private val block = 256 * 1024

    @Test fun parallelReadsReuseTheProbeAndStayWithinByteBudget() {
        val extra = CountDownLatch(1)
        val window = CountDownLatch(12)
        val allow = CountDownLatch(1)
        val issued = AtomicInteger()
        val primary = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int {
                issued.addAndGet(count)
                if (pos == 0L) Thread.sleep(60)
                if (pos >= probe + block) {
                    window.countDown()
                    if (!allow.await(5,TimeUnit.SECONDS)) throw IOException("wait timeout")
                }
                return count
            }
            override fun close() {}
        }
        val reader = ParallelVideoReader(primary,{ true },{ extra.countDown() }) {
            object : RemoteReader by primary {}
        }
        SmbVideo(block * 24L,{ reader }).use { video ->
            val data = ByteArray(block)
            val range = video.range(0)
            assertEquals(probe,range.readAt(0,data,0,probe))
            assertTrue(extra.await(2,TimeUnit.SECONDS))
            assertEquals(probe,issued.get())
            try {
                var pos = probe.toLong()
                while (pos < probe + block) {
                    pos += range.readAt(pos,data,0,block)
                }
                val next = FutureTask { range.readAt(pos,data,0,1) }
                thread { next.run() }
                assertTrue(window.await(3,TimeUnit.SECONDS))
                assertTrue(issued.get() <= probe + block + 2 * 1024 * 1024)
                allow.countDown()
                assertEquals(1,next.get(3,TimeUnit.SECONDS))
            } finally { allow.countDown() }
        }
    }

    @Test fun extraFailureRetriesOnlyThatRangeOnPrimary() {
        val added = CountDownLatch(1)
        val occupied = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = AtomicInteger()
        val calls = ConcurrentLinkedQueue<Long>()
        val count = AtomicInteger(1)
        val offered = AtomicBoolean()
        val original = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int {
                calls.add(pos)
                if (pos == 0L) Thread.sleep(60)
                if (pos == 1L) {
                    occupied.countDown()
                    check(release.await(4,TimeUnit.SECONDS))
                }
                dest[offset] = pos.toByte()
                return 1
            }
            override fun close() { closed.incrementAndGet() }
        }
        val reader = ParallelVideoReader(original,{ true },{ count.set(it); added.countDown() }) {
            if (!offered.compareAndSet(false,true)) throw IOException("server limit")
            object : RemoteReader {
                override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int = throw EOFException()
                override fun close() { closed.incrementAndGet() }
            }
        }
        reader.use {
            val out = ByteArray(3)
            reader.readAt(0,out,0,1)
            assertTrue(added.await(2,TimeUnit.SECONDS))
            val busy = thread { reader.readAt(1,out,1,1) }
            try {
                assertTrue(occupied.await(2,TimeUnit.SECONDS))
                assertEquals(1,reader.readAt(2,out,2,1))
                assertEquals(1,count.get())
            } finally {
                release.countDown()
                busy.join(3000)
            }
            assertEquals(listOf(0L,1L,2L),calls.toList())
            assertArrayEquals(byteArrayOf(0,1,2),out)
        }
        assertEquals(2,closed.get())
    }

    @Test fun lateChannelAfterPlaybackEndsIsClosedWithoutUse() {
        val ready = CountDownLatch(1)
        val allow = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val used = AtomicBoolean()
        val primary = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int {
                Thread.sleep(60)
                return count
            }
            override fun close() {}
        }
        ParallelVideoReader(primary,{ true },{ used.set(true) }) {
            ready.countDown()
            check(allow.await(3,TimeUnit.SECONDS))
            object : RemoteReader by primary {
                override fun close() { closed.countDown() }
            }
        }.use {
            it.readAt(0,ByteArray(1),0,1)
            assertTrue(ready.await(2,TimeUnit.SECONDS))
        }
        allow.countDown()
        assertTrue(closed.await(2,TimeUnit.SECONDS))
        assertFalse(used.get())
    }

    @Test fun boundedProbeShortRepliesAndSeekAtLargeOffset() {
        val size = 9L * 1024 * 1024 * 1024
        val calls = ConcurrentLinkedQueue<Pair<Long,Int>>()
        val opened = AtomicInteger()
        val closed = CountDownLatch(1)
        val fake = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int {
                val n = minOf(count,7301)
                calls.add(pos to n)
                repeat(n) { dest[offset + it] = ((pos + it) % 131).toByte() }
                return n
            }
            override fun close() { closed.countDown() }
        }
        SmbVideo(size,{ opened.incrementAndGet(); fake }).use { video ->
            val one = ByteArray(1)
            video.range(0).use { assertEquals(1,it.readAt(0,one,0,1)) }
            assertEquals(probe,calls.sumOf { it.second })
            val tail = size - 411
            val out = ByteArray(415)
            video.range(tail,311).use {
                val cursor = StreamCursor(it,size,tail,311,true)
                assertEquals(0,cursor.read(out,1,0))
                assertEquals(311,cursor.read(out,1,400))
                assertEquals(-1,cursor.read(out,1,1))
            }
            repeat(311) { assertEquals(((tail + it) % 131).toByte(),out[it + 1]) }
            assertEquals(probe + 311,calls.sumOf { it.second })
            assertEquals(1,opened.get())
            assertTrue(calls.all { it.first < probe || it.first >= tail })
        }
        assertTrue(closed.await(3,TimeUnit.SECONDS))
    }

    @Test fun speculativeReadsOverlapStayBoundedAndDoNotContaminateSeek() {
        val ready = CountDownLatch(7)
        val allow = CountDownLatch(1)
        val issued = AtomicInteger()
        val running = AtomicInteger()
        val closed = CountDownLatch(1)
        val size = 20L * block
        val fake = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int): Int {
                running.incrementAndGet()
                try {
                    issued.addAndGet(count)
                    if (pos >= probe + 2 * block && pos < size - probe) {
                        ready.countDown()
                        if (!allow.await(5,TimeUnit.SECONDS)) throw IOException("overflow")
                    }
                    dest.fill((pos / block).toByte(),offset,offset + count)
                    return count
                } finally { running.decrementAndGet() }
            }
            override fun close() {
                assertEquals(0,running.get())
                closed.countDown()
            }
        }
        val video = SmbVideo(size,{fake})
        try {
            val data = ByteArray(block)
            val current = video.range(0)
            assertEquals(probe,current.readAt(0,data,0,probe))
            assertEquals(block,current.readAt(probe.toLong(),data,0,block))
            assertEquals(4,current.readAt((probe + block).toLong(),data,0,4))
            assertTrue(ready.await(3,TimeUnit.SECONDS))
            assertEquals(probe + block + 8 * block,issued.get())
            val last = video.range(size - 10)
            assertThrows(InterruptedIOException::class.java) {
                current.readAt((probe + block + 4).toLong(),data,0,4)
            }
            assertEquals(10,last.readAt(size - 10,data,0,block))
            assertEquals(19,data[0].toInt())
            video.close()
            assertFalse(closed.await(40,TimeUnit.MILLISECONDS))
        } finally { allow.countDown(); video.close() }
        assertTrue(closed.await(3,TimeUnit.SECONDS))
    }

    @Test fun prematureEofIsNeverZeroPadded() {
        val stub = object : RemoteReader {
            override fun readAt(pos: Long,dest: ByteArray,offset: Int,count: Int) = if (pos == 0L) 10 else -1
            override fun close() = Unit
        }
        SmbVideo(500L,{ stub }).use { video ->
            assertThrows(EOFException::class.java) { video.range(0).readAt(0,ByteArray(40),0,40) }
            assertThrows(IllegalArgumentException::class.java) { video.range(501) }
        }
    }

    // Model a fixed delay on the request path, not a sleep between successive
    // reads. The loopback SMB server and the JVM client both speak real SMB.
    @Test fun compareSerialAndPipelinedSmbThroughDelayedConnection() {
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val host = InetAddress.getByName("127.0.0.1")
        val delayed = AtomicBoolean()
        val queue = Executors.newSingleThreadScheduledExecutor()
        val data = ByteArray(4 * 1024 * 1024 + 79).also { java.util.Random(12).nextBytes(it) }
        val file = File.createTempFile("isles-speed-",".mp4")
        file.writeBytes(data)
        try {
            ServerSocket(0,4,host).use { listener ->
                thread(isDaemon = true) {
                    try {
                        listener.accept().use { client ->
                            Socket(host,15445).use { server ->
                                server.tcpNoDelay = true
                                client.tcpNoDelay = true
                                thread(isDaemon = true) {
                                    try { server.getInputStream().copyTo(client.getOutputStream()) }
                                    catch (_: IOException) {} finally { client.close() }
                                }
                                val bytes = ByteArray(32768)
                                val send = server.getOutputStream()
                                while (true) {
                                    val n = client.getInputStream().read(bytes)
                                    if (n < 0) break
                                    val packet = bytes.copyOf(n)
                                    queue.schedule({ send.write(packet) },if (delayed.get()) 60L else 0L,TimeUnit.MILLISECONDS)
                                }
                            }
                        }
                    } catch (_: IOException) {} catch (_: RejectedExecutionException) {}
                }
                SmbVolume("127.0.0.1:${listener.localPort}/sample","tester","sample-only").use { smb ->
                    val target = File(smb.root,file.name)
                    smb.upload(file,target) {}
                    val item = smb.list(smb.root).single { it.file == target }
                    fun readAll(cursor: StreamCursor) {
                        val output = ByteArray(data.size)
                        var n = 0
                        while (n < data.size) {
                            val count = cursor.read(output,n,minOf(62007,data.size - n))
                            assertTrue(count > 0)
                            n += count
                        }
                        assertEquals(-1,cursor.read(output,0,1))
                        assertArrayEquals(data,output)
                    }
                    delayed.set(true)
                    val start = System.nanoTime()
                    val endSerial = smb.reader(target).use {
                        readAll(StreamCursor(it,item.size,0))
                        System.nanoTime()
                    }
                    val mid = System.nanoTime()
                    VideoInput(smb,item).use { input ->
                        input.range(0,-1).use { readAll(StreamCursor(it,item.size,0,-1,input.buffered)) }
                        val finish = System.nanoTime()
                        assertEquals(item.size,input.totalBytes)
                        val before = (endSerial - start) / 1_000_000L
                        val after = (finish - mid) / 1_000_000L
                        println("SMB 60 ms / ${item.size} bytes: serial ${before}ms, pipeline ${after}ms")
                        delayed.set(false)
                        val tail = ByteArray(22)
                        input.range(item.size - 22,-1).use { assertEquals(22,it.readAt(item.size - 22,tail,0,22)) }
                        assertArrayEquals(data.takeLast(22).toByteArray(),tail)
                        assertEquals(item.size + 22,input.totalBytes)
                    }
                    assertEquals(1,smb.sessionStarts.value)
                }
            }
        } finally {
            queue.shutdownNow()
            file.delete()
        }
    }
}
