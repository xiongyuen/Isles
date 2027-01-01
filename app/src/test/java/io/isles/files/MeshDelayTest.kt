package io.isles.files

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.*
import java.net.*
import java.util.concurrent.*
import kotlin.concurrent.thread

// Delay the overlay's own encrypted traffic in both directions. Delaying
// only SMB requests does not exercise the virtual TCP window or its ACKs.
class MeshDelayTest {
    @Test(timeout = 100000) fun highLatencyDirectPeer() {
        val bin = System.getenv("ISLES_EASYTIER_TEST")
        assumeTrue(!bin.isNullOrEmpty() && !System.getenv("ISLES_PEER_TEST").isNullOrEmpty() &&
            System.getenv("ISLES_SMB_TEST") == "true")
        val local = InetAddress.getByName("127.0.0.1")
        val peer = ProcessBuilder(System.getenv("ISLES_PEER_TEST")).start()
        val file = File.createTempFile("isles-stream-",".mp4")
        val timers = List(2) { Executors.newSingleThreadScheduledExecutor() }
        val listener = ServerSocket(0,4,local)
        try {
            val log = peer.inputStream.bufferedReader()
            val origin = URI(log.readLine())
            val pin = log.readLine()
            val data = ByteArray(16 * 1024 * 1024 + 19).also { java.util.Random(24).nextBytes(it) }
            file.writeBytes(data)
            SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use {
                it.upload(file,File(it.root,file.name)) {}
            }
            fun pipe(src: Socket, dst: Socket, index: Int) = thread(isDaemon = true) {
                try {
                    val incoming = src.getInputStream()
                    val outgoing = dst.getOutputStream()
                    val buf = ByteArray(65536)
                    while (true) {
                        val size = incoming.read(buf)
                        if (size == -1) break
                        val chunk = buf.copyOf(size)
                        timers[index].schedule({ outgoing.write(chunk) },50,TimeUnit.MILLISECONDS)
                    }
                } catch (_: IOException) {} catch (_: RejectedExecutionException) {}
                finally { src.close(); dst.close() }
            }
            thread(isDaemon = true) {
                try {
                    val client = listener.accept()
                    val server = Socket(local,origin.port)
                    client.tcpNoDelay = true
                    server.tcpNoDelay = true
                    pipe(client,server,0)
                    pipe(server,client,1)
                } catch (_: IOException) {}
            }
            val seed = "tcp://127.0.0.1:${listener.localPort}"
            val cfg = MeshConfig("isles-test","test-only",seed,"10.123.44.6","10.123.44.1",
                policy = MeshPolicy(true,true,mapOf(seed to pin),mapOf("office" to "test-group-only")))
            MeshNetwork.install(cfg,File(requireNotNull(bin)))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
            while (MeshNetwork.status().devices.isEmpty() && System.nanoTime() < until) Thread.sleep(200)
            checkDirectStart(setOf("10.123.44.1"))
            val initial = MeshNetwork.coreStarts.value
            fun volume() = SmbVolume("10.123.44.1:15445/sample","tester","sample-only")
            volume().use { smb ->
                val item = smb.list(smb.root).single { it.name == file.name }
                fun measure(name: String, work: (ByteArray) -> Unit) {
                    val out = ByteArray(data.size)
                    val start = System.nanoTime()
                    work(out)
                    val ms = (System.nanoTime() - start) / 1000000
                    assertArrayEquals(data,out)
                    println("EasyTier 100 ms, $name, ${out.size} bytes: ${ms}ms")
                }
                measure("single") { out ->
                    SmbVideo(item.size,{ smb.reader(item.file) }).use { movie ->
                        movie.range(0).use { input ->
                            var n = 0
                            while (n < out.size) {
                                val count = input.readAt(n.toLong(),out,n,minOf(out.size-n,65536))
                                assertTrue(count > 0)
                                n += count
                            }
                        }
                    }
                }
                VideoInput(smb,item).use { video ->
                    measure("player") { out ->
                        video.range(0,-1).use { input ->
                            val cursor = StreamCursor(input,item.size,0,-1,video.buffered)
                            var n = 0
                            var steadyStart = 0L
                            while (n < out.size) {
                                val k = cursor.read(out,n,minOf(65536,out.size-n))
                                assertTrue(k > 0)
                                n += k
                                if (n == 4 * 1024 * 1024) steadyStart = System.nanoTime()
                            }
                            assertTrue(steadyStart > 0L)
                            println("Final 12 MiB: ${(System.nanoTime() - steadyStart) / 1_000_000}ms")
                        }
                        println("SMB channels: ${video.channels}")
                        assertTrue(video.channels in 2..6)
                        assertEquals(item.size,video.totalBytes)
                    }
                    val buffer = ByteArray(65536)
                    for (pos in listOf(200000,12345678,2)) {
                        video.range(pos.toLong(),-1).use { input ->
                            assertEquals(buffer.size,input.readAt(pos.toLong(),buffer,0,buffer.size))
                            assertArrayEquals(data.copyOfRange(pos,pos + buffer.size),buffer)
                            input.readAt(pos.toLong() + buffer.size,buffer,0,1)
                        }
                    }
                }
                assertEquals(1,smb.sessionStarts.value)
                checkDirectStart(setOf("10.123.44.1"))
                assertEquals(initial,MeshNetwork.coreStarts.value)
            }
        } finally {
            MeshNetwork.install(null,null)
            listener.close()
            timers.forEach { it.shutdownNow() }
            peer.outputStream.close()
            if (!peer.waitFor(2,TimeUnit.SECONDS)) peer.destroyForcibly()
            file.delete()
        }
    }
}
