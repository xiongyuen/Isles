package io.isles.files

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import kotlin.concurrent.thread
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NetworkTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun copyFallbackIsRestrictedToUnsupportedControlRequests() {
        fun unsupported(code: Long, command: SMB2MessageCommandCode = SMB2MessageCommandCode.SMB2_IOCTL) =
            SMBApiException(code, command, "test", null).copyUnsupported()
        assertTrue(unsupported(0xC0000010L))
        assertTrue(unsupported(0xC00000BBL))
        assertTrue(unsupported(0xC0000002L))
        assertFalse(unsupported(0xC00000BBL, SMB2MessageCommandCode.SMB2_CREATE))
        assertFalse(unsupported(0xC0000022L)) // access denied
        assertFalse(unsupported(0xC000007FL)) // disk full
        assertFalse(unsupported(0xC00000B5L)) // timeout
    }

    @Test fun smbTimeoutShowsTheFailedStep() {
        val e = IOException(java.util.concurrent.TimeoutException())
        assertTrue(smbError(e, "host:445", false).contains("连接 host:445 超时"))
        assertTrue(smbError(e, "host:445", true).contains("读取共享列表超时"))
        assertTrue(smbError(e, "host:445", false, true).contains("文件夹超时"))
    }

    @Test fun davLoginShorthandAndExplicitAddress() {
        assertEquals("http://192.168.50.137:8888", davAddress(" 192.168.50.137 "))
        assertEquals("http://10.42.1.4:8080/photos", davAddress("10.42.1.4:8080/photos"))
        assertEquals("https://nas.local:5006/dav", davAddress("nas.local:5006/dav"))
        assertEquals("https://192.168.50.137:8888", davAddress("https://192.168.50.137:8888"))
        assertEquals("http://192.168.50.137:8888/", davAddress("http://192.168.50.137:8888/"))
        assertEquals("https://example.com", davAddress("example.com"))
    }

    @Test fun streamingSeeksWithoutDownloadingTheGap() {
        val offsets = mutableListOf<Long>()
        val fileSize = 8L * 1024 * 1024 * 1024
        val reader = object : RemoteReader {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
                offsets.add(pos)
                repeat(count) { dest[offset + it] = ((pos + it) % 127).toByte() }
                return count
            }
            override fun close() = Unit
        }
        val b = ByteArray(128)
        assertEquals(128, StreamCursor(reader, fileSize, 0).read(b, 0, 128))
        val tail = StreamCursor(reader, fileSize, fileSize - 48)
        assertEquals(48, tail.read(b, 0, 128))
        assertEquals(((fileSize - 48) % 127).toByte(), b.first())
        assertEquals(-1, tail.read(b, 0, 128))
        assertEquals(listOf(0L, fileSize - 256 * 1024), offsets)
        val bounded = StreamCursor(reader, fileSize, 300, 15)
        assertEquals(15, bounded.read(b, 0, 100))
        assertEquals(-1, bounded.read(b, 0, 1))
    }

    @Test fun onlyMatchingVideoCopiesAreSelectable() {
        fun e(path: String) = Entry(File(path), false, 300L, 0L)
        val main = e("Camera/video.mov")
        val items = listOf(e("Camera/video.mov.isles-480p.mp4"), e("Camera/video.mov.isles-720p.mp4"),
            e("Other/video.mov.isles-360p.mp4"), e("Camera/video.mp4.isles-360p.mp4"))
        assertEquals(listOf("原画","720p","480p"), versionsOf(main, items).map { it.title })
    }

    @Test fun cacheUsesPrivateDirectoryAndCleansIncompleteFiles() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("example"))
            server.enqueue(MockResponse().setBody("truncated"))
            val parent = File(temp.root, "alias/../preview")
            DavVolume(server.url("/").toString(), "", "").use { dav ->
                val e = Entry(File(dav.root, "Picture backup/Camera/IMG_20220422_182425.jpg"), false, 7, 0)
                val output = dav.cacheForOpen(e, parent) {}
                assertEquals("example", output.readText())
                assertEquals(e.name, output.name)
                assertEquals(parent.canonicalFile, output.canonicalFile.parentFile?.parentFile)
                assertThrows(IOException::class.java) { dav.cacheForOpen(e, parent) {} }
                assertEquals(1, parent.canonicalFile.listFiles()!!.size)
                assertEquals("GET", server.takeRequest().method)
            }
        }
    }

    @Test fun davVideoRangesSeekAndReuseBlock() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 262144-262149/262150").setBody("sample"))
            DavVolume(server.url("/").toString(), "", "").use { dav ->
                dav.reader(File(dav.root, "clip.mp4")).use { reader ->
                    val window = PreviewWindow(reader, 262150, {}, budget = 6)
                    val bytes = ByteArray(4)
                    assertEquals(4, window.readAt(262146, bytes, 0, 4))
                    assertEquals("mple", String(bytes))
                    assertEquals(3, window.readAt(262144, bytes, 1, 3))
                    assertEquals("msam", String(bytes))
                    assertEquals(-1, window.readAt(262150, bytes, 0, 4))
                    assertThrows(IOException::class.java) { window.readAt(0, bytes, 0, 4) }
                    assertEquals("bytes=262144-262149", server.takeRequest().getHeader("Range"))
                    assertEquals(1, server.requestCount)
                }
            }
        }
    }

    @Test fun smbPathsAndSession() {
        SmbVolume("\\\\nas\\共享 盘", "test", "dummy", "").use { smb ->
            assertEquals("子目录", smb.relativePath(File(smb.root, "子目录")))
            assertThrows(IllegalArgumentException::class.java) { smb.relativePath(File(smb.root, "../other")) }
            assertThrows(IllegalArgumentException::class.java) { smb.relativePath(File(smb.root, "bad?x=3")) }
        }
        for (addr in listOf("nas", "192.168.1.10", "smb://nas/", "nas:1445")) {
            SmbVolume(addr, "", "").use { smb ->
                assertTrue(smb.serverRoot(smb.root))
                assertEquals("子目录", smb.relativePath(File(smb.root, "myshare/子目录")))
            }
        }
        assertThrows(IllegalArgumentException::class.java) { SmbVolume("http://nas/path", "", "") }
    }

    @Test fun smbProtectsServerAndShareRootsAndChecksNamesBeforeConnecting() {
        SmbVolume("nas", "", "").use { smb ->
            val share = File(smb.root, "media")
            assertFalse(smb.editable(smb.root))
            assertFalse(smb.editable(share))
            assertTrue(smb.editable(smb.child(share, "相册 1")))
            assertThrows(IllegalArgumentException::class.java) { smb.mkdir(share) }
            assertThrows(IllegalArgumentException::class.java) { smb.deleteOne(Entry(share, true, 0, 0)) }
            for (name in listOf("", ".", "..", "a/b", "a\\b", "abc.", "x:", "?", "x ")) {
                assertThrows(IllegalArgumentException::class.java) { smb.child(share, name) }
            }
        }
        SmbVolume("nas/media/family", "", "").use { smb ->
            assertFalse(smb.editable(smb.root))
            assertTrue(smb.editable(smb.child(smb.root, "album")))
            val link = Entry(File(smb.root, "link"), true, 0, 0, reparse = true)
            assertThrows(IllegalArgumentException::class.java) { smb.deleteOne(link) }
        }
    }

    @Test fun webDavListingAndDownload() {
        MockWebServer().use { server ->
            val listing = """<D:multistatus xmlns:D="DAV:">
                <D:response><D:href>/dav/</D:href></D:response>
                <D:response><D:href>/dav/%E5%9B%BE%20x.txt</D:href><D:propstat><D:prop>
                <D:getcontentlength>6</D:getcontentlength></D:prop></D:propstat></D:response>
                <D:response><D:href>/dav/folder/</D:href><D:resourcetype><D:collection/></D:resourcetype></D:response>
                <D:response><D:href>/dav/%2Foutside</D:href></D:response>
                <D:response><D:href>/dav/folder/nested</D:href></D:response>
                <D:response><D:href>https://other.invalid/dav/file</D:href></D:response>
                </D:multistatus>"""
            repeat(2) { server.enqueue(MockResponse().setResponseCode(207).setBody(listing)) }
            server.enqueue(MockResponse().setBody("sample"))
            DavVolume(server.url("/dav").toString(), "test", "example").use { dav ->
                val files = dav.list(dav.root)
                assertEquals(listOf("图 x.txt","folder"), files.map { it.name })
                assertTrue(files.last().folder)
                val req = server.takeRequest()
                assertEquals("PROPFIND", req.method)
                assertEquals("1", req.getHeader("Depth"))
                assertNotNull(req.getHeader("Authorization"))
                val fs = LocalFiles(temp.root)
                dav.download(files.first().file, fs, fs.root) {}
                assertEquals("sample", File(fs.root, "图 x.txt").readText())
                server.takeRequest()
                assertEquals("/dav/%E5%9B%BE%20x.txt", server.takeRequest().path)
            }
        }
    }

    @Test fun webDavUploadAndConflict() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(201))
            server.enqueue(MockResponse().setResponseCode(412))
            DavVolume(server.url("/").toString(), "", "").use { dav ->
                val fs = LocalFiles(temp.root)
                val folder = fs.create(fs.root, "a", true)
                val file = fs.create(folder, "hello.txt", false).apply { writeText("abc") }
                dav.send(folder, fs, dav.root) {}
                assertEquals("MKCOL", server.takeRequest().method)
                val put = server.takeRequest()
                assertEquals("/a/hello.txt", put.path)
                assertEquals("PUT", put.method)
                assertEquals("*", put.getHeader("If-None-Match"))
                assertEquals("abc", put.body.readUtf8())
                assertThrows(IOException::class.java) { dav.send(file, fs, dav.root) {} }
                assertTrue(file.exists())
            }
        }
    }

    @Test fun webDavRejectsRedirectAndUnsafeXml() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", "/elsewhere"))
            server.enqueue(MockResponse().setResponseCode(207).setBody("<!DOCTYPE foo><foo/>"))
            DavVolume(server.url("/").toString(), "me", "sample").use { dav ->
                assertThrows(IOException::class.java) { dav.list(dav.root) }
                assertThrows(IllegalArgumentException::class.java) { dav.list(dav.root) }
                assertEquals(2, server.requestCount)
            }
        }
    }
}

class SmbLoopbackTest {
    @Test fun sameShareCopyHandlesMultipleChunksAndCancellationWithoutPublishingParts() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val local = LocalFiles(temp.root)
        val address = "127.0.0.1:15445/sample"
        val ops = SmbOperations(local) {}
        SmbVolume(address, "tester", "sample-only").use { smb ->
            val folder = smb.child(smb.root, "server-copy")
            smb.mkdir(folder)
            val file = temp.newFile("large-photo.bin")
            val bytes = ByteArray(16 * 1024 * 1024 + 541) { (it % 251).toByte() }
            file.writeBytes(bytes)
            smb.upload(file, smb.child(smb.root, file.name)) {}
            val entry = smb.list(smb.root).single { it.name == file.name }
            val events = mutableListOf<CopyProgress>()
            var stop = false
            val cancelling = SmbOperations(local) { if (stop) throw java.util.concurrent.CancellationException() }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                cancelling.paste(entry, smb, folder, smb, false) { if (it.done > 0) stop = true }
            }
            assertTrue(smb.list(folder).isEmpty())
            assertThrows(IllegalArgumentException::class.java) {
                ops.paste(entry.copy(modified = entry.modified + 1), smb, folder, smb, false)
            }
            assertTrue(smb.list(folder).isEmpty())
            val published = mutableListOf<Entry>()
            val result = ops.paste(entry, smb, folder, smb, false, published = { published.add(it) }) { events.add(it) }
            assertEquals(bytes.size.toLong(), events.last().done)
            val mode = System.getenv("ISLES_COPY_TEST")
            if (mode == "server") assertEquals(setOf(CopyStep.SERVER), events.map { it.step }.toSet())
            if (mode == "relay") assertEquals(setOf(CopyStep.RELAY, CopyStep.VERIFY), events.map { it.step }.toSet())
            assertThrows(IOException::class.java) {
                ops.paste(entry, smb, folder, smb, false, published = { published.add(it) })
            }
            assertEquals(result, published.single().file)
            assertEquals(published.single(), smb.list(folder).single())
            assertEquals(entry, smb.list(smb.root).single { it.name == file.name })
            val out = ByteArrayOutputStream()
            smb.read(result, out) {}
            assertArrayEquals(bytes, out.toByteArray())
            ops.delete(smb, smb.list(smb.root).single { it.file == folder })
            smb.deleteOne(entry)
        }
    }

    @Test fun sameShareTreeCopyPreservesEmptyItemsAndCrossShareAlwaysRelays() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val local = LocalFiles(temp.root)
        val ops = SmbOperations(local) {}
        SmbVolume("127.0.0.1:15445","tester","sample-only").use { smb ->
            val share = File(smb.root, "sample")
            val tree = smb.child(share, "树形副本")
            val dest = smb.child(share, "复制目标")
            smb.mkdir(tree)
            smb.mkdir(dest)
            smb.mkdir(smb.child(tree, "empty"))
            val src = temp.newFile("test.bin")
            smb.upload(src, smb.child(tree, "zero")) {}
            src.writeText("unchanged")
            smb.upload(src, smb.child(tree, src.name)) {}
            val parent = smb.list(share).single { it.file == tree }
            val same = ops.paste(parent, smb, dest, smb, false)
            val copied = smb.list(same)
            assertTrue(copied.single { it.name == "empty" }.folder)
            assertEquals(0L, copied.single { it.name == "zero" }.size)
            val data = copied.single { it.name == src.name }
            val steps = mutableSetOf<CopyStep>()
            val other = File(smb.root, "second")
            val cross = ops.paste(data, smb, other, smb, false) { steps.add(it.step) }
            assertEquals(setOf(CopyStep.RELAY, CopyStep.VERIFY), steps)
            val out = ByteArrayOutputStream()
            smb.read(cross, out) {}
            assertArrayEquals(src.readBytes(), out.toByteArray())
            smb.deleteOne(smb.list(other).single { it.file == cross })
            ops.delete(smb, smb.list(share).single { it.file == dest })
            ops.delete(smb, parent)
        }
    }

    // Drop the next request in transit so the client learns of the disconnect
    // while awaiting a response, not by checking an already closed socket.
    @Test fun reconnectsMidReadAndNeverReplaysMutations() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val loopback = InetAddress.getByName("127.0.0.1")
        val connections = AtomicInteger()
        val dropNext = AtomicBoolean()
        fun relay(from: Socket, to: Socket, outbound: Boolean) = thread(isDaemon = true) {
            try {
                from.use { source -> to.use { target ->
                    val bytes = ByteArray(32768)
                    val input = source.getInputStream()
                    val output = target.getOutputStream()
                    while (true) {
                        val count = input.read(bytes)
                        if (count < 0) break
                        if (outbound && dropNext.compareAndSet(true, false)) {
                            source.setSoLinger(true, 0)
                            break
                        }
                        output.write(bytes, 0, count)
                    }
                } }
            } catch (_: IOException) { /* peer closed */ }
        }
        ServerSocket(0, 8, loopback).use { listener ->
            thread(isDaemon = true) {
                try {
                    while (!listener.isClosed) {
                        val device = listener.accept()
                        val server = Socket(loopback, 15445)
                        connections.incrementAndGet()
                        relay(device, server, true)
                        relay(server, device, false)
                    }
                } catch (_: IOException) { /* listener closed */ }
            }
            SmbVolume("127.0.0.1:${listener.localPort}/sample", "tester", "sample-only").use { smb ->
                val original = ByteArray(8192) { (it % 251).toByte() }
                val source = temp.newFile("resume.bin").apply { writeBytes(original) }
                val file = smb.child(smb.root, source.name)
                smb.upload(source, file) {}
                val data = ByteArray(original.size)
                smb.reader(file).use { reader ->
                    assertEquals(321, reader.readAt(0, data, 0, 321))
                    val before = connections.get()
                    dropNext.set(true)
                    assertEquals(2000, reader.readAt(321, data, 321, 2000))
                    assertFalse(dropNext.get())
                    assertEquals(before + 1, connections.get())
                    smb.listDirectory(smb.root, refresh = true)
                    assertEquals(before + 2, connections.get())
                    val remaining = data.size - 2321
                    assertEquals(remaining, reader.readAt(2321, data, 2321, remaining))
                    assertArrayEquals(original, data)
                }
                val expected = smb.list(smb.root)
                val saved = expected.single { it.file == file }
                data.fill(0)
                VideoInput(smb,saved).use { movie ->
                    movie.range(0,321).use { assertEquals(321,it.readAt(0,data,0,321)) }
                    val logins = smb.sessionStarts.value
                    dropNext.set(true)
                    val n = data.size - 321
                    movie.range(321,-1).use { assertEquals(n,it.readAt(321,data,321,n)) }
                    assertFalse(dropNext.get())
                    assertEquals(logins + 1,smb.sessionStarts.value)
                    assertArrayEquals(original,data)
                }
                val before = connections.get()
                dropNext.set(true)
                assertEquals(expected, smb.list(smb.root))
                assertEquals(before + 1, connections.get())
                dropNext.set(true)
                assertThrows(IOException::class.java) { smb.mkdir(smb.child(smb.root, "not-retried")) }
                assertEquals(before + 1, connections.get())
                assertEquals(expected, smb.list(smb.root))
            }
        }
    }

    @Test fun reopenedReaderRejectsReplacementFile() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        SmbVolume("127.0.0.1:15445/sample", "tester", "sample-only").use { smb ->
            val source = temp.newFile("changed.bin").apply { writeText("original") }
            val file = smb.child(smb.root, source.name)
            smb.upload(source, file) {}
            smb.reader(file).use { reader ->
                val data = ByteArray(8)
                assertEquals(4, reader.readAt(0, data, 0, 4))
                val entry = smb.listDirectory(smb.root, refresh = true).single { it.file == file }
                smb.deleteOne(entry)
                source.writeText("another version")
                smb.upload(source, file) {}
                val error = assertThrows(IllegalArgumentException::class.java) {
                    reader.readAt(4, data, 4, 4)
                }
                assertTrue(error.message.orEmpty().contains("文件已变化"))
                assertArrayEquals(byteArrayOf(0, 0, 0, 0), data.copyOfRange(4, 8))
            }
        }
    }

    @Test fun smbFolderOperationsAndConflicts() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val local = LocalFiles(temp.root)
        val ops = SmbOperations(local) {}
        SmbVolume("127.0.0.1:15445", "tester", "sample-only").use { smb ->
            val dir = File(smb.root, "sample")
            val a = smb.child(dir, "文档 1")
            val b = smb.child(dir, "文档 2")
            smb.mkdir(a)
            smb.mkdir(b)
            fun entry(file: File) = smb.list(file.parentFile!!).single { it.file == file }
            assertTrue(entry(a).folder)
            assertThrows(IOException::class.java) { smb.mkdir(a) }
            val file = local.create(local.root, "文档.txt", false).apply { writeText("original") }
            smb.send(file, local, a) {}
            val src = entry(File(a, file.name))
            assertThrows(IllegalArgumentException::class.java) { smb.deleteOne(src.copy(size=42)) }
            file.writeText("other text")
            smb.send(file, local, b) {}
            assertThrows(IOException::class.java) { ops.paste(src, smb, b, smb, true) }
            fun read(path: File) = ByteArrayOutputStream().also { smb.read(path, it) {} }.toString("UTF-8")
            assertEquals("other text", read(File(b, file.name)))
            assertEquals("original", read(src.file))
            ops.delete(smb, entry(File(b, file.name)))
            assertTrue(smb.list(b).isEmpty())
            val moved = ops.paste(src, smb, b, smb, true)
            assertTrue(smb.list(a).isEmpty())
            assertEquals("original", read(moved))
            val renamed = smb.child(b, "改名.txt")
            smb.move(entry(moved), renamed)
            assertThrows(IllegalArgumentException::class.java) { ops.paste(entry(b), smb, b, smb, true) }
            val nested = ops.paste(entry(b), smb, a, smb, true)
            assertEquals("original", read(File(nested, renamed.name)))
            ops.delete(smb, entry(a))
            assertTrue(smb.list(dir).none { it.file == a || it.file == b })
        }
    }

    @Test fun smbCrossShareAndPhoneMovePreserveAllBytes() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val fs = LocalFiles(temp.root)
        val ops = SmbOperations(fs) {}
        SmbVolume("127.0.0.1:15445", "tester", "sample-only").use { smb ->
            val src = fs.create(fs.root, "cross", true)
            val bytes = ByteArray(700000) { (it % 251).toByte() }
            fs.create(src, "data", false).writeBytes(bytes)
            fs.create(src, "empty", true)
            val dir = File(smb.root, "sample")
            val other = File(smb.root, "second")
            val phone = fs.list(fs.root).single()
            var checks = 0
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                SmbOperations(fs) { if (++checks == 9) throw java.util.concurrent.CancellationException() }
                    .paste(phone, null, dir, smb, true)
            }
            assertArrayEquals(bytes, File(src, "data").readBytes())
            assertTrue(smb.list(dir).none { it.name == src.name || it.name.startsWith(".isles-paste-") })
            val uploaded = ops.paste(phone, null, dir, smb, true)
            assertFalse(src.exists())
            val moved = ops.paste(smb.list(dir).single { it.file == uploaded }, smb, other, smb, true)
            assertTrue(smb.list(dir).none { it.file == uploaded })
            val back = ops.paste(smb.list(other).single { it.file == moved }, smb, fs.root, null, true)
            assertArrayEquals(bytes, File(back, "data").readBytes())
            assertTrue(File(back, "empty").isDirectory)
            assertTrue(smb.list(other).none { it.file == moved })
        }
    }

    @Test fun smbCopyKeepsSourceAndChangedFileCannotBeMoved() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val fs = LocalFiles(temp.root)
        val ops = SmbOperations(fs) {}
        SmbVolume("127.0.0.1:15445/sample", "tester", "sample-only").use { smb ->
            val dir = smb.child(smb.root, "copy-target")
            smb.mkdir(dir)
            val file = fs.create(fs.root, "跨目录.bin", false).apply { writeText("first") }
            val stale = fs.list(fs.root).single()
            file.writeText("changed after cutting")
            assertThrows(IllegalArgumentException::class.java) { ops.paste(stale, null, smb.root, smb, true) }
            assertTrue(file.isFile)
            assertTrue(smb.list(smb.root).none { it.name == file.name || it.name.startsWith(".isles-paste-") })
            val remote = ops.paste(fs.list(fs.root).single(), null, smb.root, smb, true)
            assertFalse(file.exists())
            val source = smb.list(smb.root).single { it.file == remote }
            val copy = ops.paste(source, smb, dir, smb, false)
            for (f in listOf(remote, copy)) {
                val bytes = ByteArrayOutputStream()
                smb.read(f, bytes) {}
                assertEquals("changed after cutting", bytes.toString("UTF-8"))
            }
            ops.delete(smb, smb.list(smb.root).single { it.file == dir })
            assertTrue(smb.list(smb.root).any { it.file == remote })
            ops.delete(smb, source)
        }
    }

    @Test fun listSharesWithJustHostAndPort() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        SmbVolume("127.0.0.1:15445", "tester", "sample-only").use { smb ->
            val shares = smb.list(smb.root)
            val share = shares.single { it.name == "sample" }
            assertTrue(share.folder)
            assertSame(shares, smb.listDirectory(smb.root))
            smb.list(share.file)
            assertSame(shares, smb.list(smb.root))
            val fresh = smb.listDirectory(smb.root, refresh = true)
            assertNotSame(shares, fresh)
            assertEquals(shares, fresh)
            assertSame(fresh, smb.list(smb.root))
            smb.listDirectory(share.file, refresh = true)
        }
    }
    @get:Rule val temp = TemporaryFolder()
    @Test fun roundTripWithDisposableServer() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        SmbVolume("smb://127.0.0.1:15445/sample", "tester", "sample-only", "").use { smb ->
            val fs = LocalFiles(temp.root)
            val content = ByteArray(540000) { (it % 93).toByte() }
            val file = fs.create(fs.root, "中文 test.txt", false).apply { writeBytes(content) }
            smb.send(file, fs, smb.root) {}
            val item = smb.list(smb.root).single { it.name == file.name }
            assertEquals(content.size.toLong(), item.size)
            val opened = smb.cacheForOpen(item, File(temp.root, "app/cache/preview")) {}
            assertArrayEquals(content, opened.readBytes())
            smb.reader(item.file).use { reader ->
                val stream = StreamCursor(reader, item.size, 524230)
                val bytes = ByteArray(180)
                val first = stream.read(bytes, 0, 180)
                assertEquals(180 - first, stream.read(bytes, first, 180 - first))
                assertArrayEquals(content.copyOfRange(524230, 524410), bytes)
            }
            smb.reader(item.file).use { reader ->
                val source = PreviewWindow(reader, item.size, {})
                val data = ByteArray(80)
                for (position in listOf(525000, 1200, 320000, 0)) {
                    assertEquals(80, source.readAt(position.toLong(), data, 0, 80))
                    assertArrayEquals(content.copyOfRange(position, position + 80), data)
                }
            }
            val dest = fs.create(fs.root, "out", true)
            smb.download(item.file, fs, dest) {}
            assertArrayEquals(content, File(dest, file.name).readBytes())
            file.writeText("new")
            assertThrows(IOException::class.java) { smb.send(file, fs, smb.root) {} }
            val bytes = ByteArrayOutputStream()
            smb.read(item.file, bytes) {}
            assertArrayEquals(content, bytes.toByteArray())
        }
    }
}
