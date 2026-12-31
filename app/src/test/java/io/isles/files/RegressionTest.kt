package io.isles.files

import java.io.*
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RegressionTest {
    @get:Rule val temp = TemporaryFolder()
    private val phone by lazy { SyncFolder(temp.newFolder("A").canonicalFile) }
    private val remote by lazy { SyncFolder(temp.newFolder("B").canonicalFile) }
    private val book by lazy { SyncBook(temp.newFolder("history")) }
    private val bin by lazy { SyncTrash(book, TrashPolicy(), { if (it) phone else remote }) }
    private val meg = 1024 * 1024
    private fun pass(direction: Direction = Direction.BOTH, trash: Boolean = true, action: (Transfer) -> Unit = {}) =
        SyncEngine(phone, remote, direction, book, trashPolicy = TrashPolicy(enabled = trash), report = action).run()

    @Test fun orderedPhotoNeighboursExcludeFoldersVideosAndOtherParents() {
        fun item(name: String) = Entry(File(phone.base, name), false, 5, 42)
        val selected = item("b.JPG")
        val items = listOf(item("c.heic"), item("video.mp4"), selected, item("x.png").copy(folder=true),
            item("other/photo.jpg"), item("a.webp"), item("link.jpg").copy(reparse=true))
        val album = Gallery(selected, items, null)
        assertEquals(1, album.position)
        assertEquals(listOf("c.heic","b.JPG","photo.jpg","a.webp"),
            Gallery(selected, items, null, true).items.map { it.name })
        assertEquals(listOf("c.heic","b.JPG","a.webp"), album.items.map { it.name })
    }

    @Test fun delayedPhotoReadsUseOnePrefixAndBoundedOrderedWindow() {
        val data = ByteArray(3*meg+113) { (it % 239).toByte() }
        val inflight = AtomicInteger()
        val peak = AtomicInteger()
        val total = AtomicInteger()
        val reader = object : RemoteReader {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
                peak.accumulateAndGet(inflight.incrementAndGet(), Math::max)
                try {
                    Thread.sleep(if (pos == 65536L) 60 else 15)
                    val n = minOf(count, 120000)
                    data.copyInto(dest, offset, pos.toInt(), pos.toInt()+n)
                    total.addAndGet(n)
                    return n
                } finally { inflight.decrementAndGet() }
            }
            override fun close() = Unit
        }
        val output = ByteArrayOutputStream()
        runBlocking {
            assertTrue(readPhoto(reader, data.size.toLong(), true, output, { true }))
            assertEquals(65536,total.getAndSet(0))
            assertEquals(0,output.size())
            for (parallel in listOf(false, true)) {
                peak.set(0)
                output.reset()
                val start = System.nanoTime()
                assertFalse(readPhoto(reader, data.size.toLong(), parallel, output, { false }))
                println("Photo window parallel=$parallel peak=${peak.get()} elapsed=${(System.nanoTime()-start)/1000000} ms")
                assertEquals(data.size,total.getAndSet(0))
                assertArrayEquals(data,output.toByteArray())
                if (parallel) assertTrue(peak.get() in 2..4) else assertEquals(1,peak.get())
            }
        }
    }

    @Test fun smbPhotoUsesOneHandleAndCancelledUploadNeverPublishes() {
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val data = ByteArray(2*meg + 13) { (it % 177).toByte() }
        val source = temp.newFile("snap.jpg").apply { writeBytes(data) }
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
            val dest = File(v.root, "${UUID.randomUUID()}.jpg")
            var steps = 0
            assertThrows(IOException::class.java) { v.upload(source, dest) { if (++steps == 2) throw IOException() } }
            assertNull(v.syncStat(dest))
            v.upload(source,dest) {}
            val out = ByteArrayOutputStream()
            v.photoReader(dest).use { reader ->
                runBlocking { readPhoto(reader, data.size.toLong(), true, out, { false }) }
            }
            assertArrayEquals(data, out.toByteArray())
        }
    }

    @Test fun changedByteInsidePrefixRestartsAndOnlyOwnedRetiredPartsCanBePurged() {
        val data = ByteArray(4*meg) { (it%73).toByte() }
        File(phone.base,"movie").writeBytes(data)
        assertThrows(IOException::class.java) { pass { if (it.done == meg.toLong()) throw IOException() } }
        val part = remote.base.listFiles()!!.single()
        RandomAccessFile(part,"rw").use { it.seek(120000); it.write(111) }
        val stray = File(remote.base, ".isles-${UUID.randomUUID()}.part").apply { writeText("other") }
        assertEquals(0,pass().resumed)
        assertArrayEquals(data,File(remote.base,"movie").readBytes())
        val copies = bin.retired()
        assertEquals(1,copies.size)
        assertEquals(1,bin.purgeRetired(copies).count)
        assertFalse(part.exists())
        assertTrue(stray.isFile)
    }

    @Test fun alteredSameStampBlocksOverwriteDeletionAndPurge() {
        val file = File(phone.base,"doc").apply { writeBytes(ByteArray(meg)) }
        val dest = File(remote.base,file.name)
        pass()
        val time = dest.lastModified()
        RandomAccessFile(dest,"rw").use { it.seek(120000); it.write(77) }
        assertTrue(dest.setLastModified(time))
        file.writeText("updated")
        assertEquals(1,pass().conflicts)
        assertEquals(meg.toLong(),dest.length())
        assertTrue(file.delete())
        assertEquals(1,pass(trash=false).conflicts)
        val receipt = bin.stage(false,Entry(dest,false,dest.length(),time),"doc",TrashKind.DELETED)
        bin.commit(receipt)
        val saved = File(remote.base,".isles-trash/${receipt.storedName}")
        saved.writeBytes(ByteArray(meg))
        assertTrue(saved.setLastModified(time))
        assertEquals(0,bin.purge(bin.items()).count)
        assertTrue(saved.exists())
    }

    @Test fun separateSameStampDeletionCheckWithoutPart() {
        val source = File(phone.base, "note").apply { writeBytes(ByteArray(meg)) }
        pass()
        val other = File(remote.base,"note")
        val time = other.lastModified()
        RandomAccessFile(other,"rw").use { it.seek(120000); it.write(3) }
        assertTrue(other.setLastModified(time))
        assertTrue(source.delete())
        assertEquals(1,pass(trash=false).conflicts)
        assertTrue(other.isFile)
    }

    @Test fun pendingSwapBeforePublishResumesFromExactArchive() {
        val file = File(phone.base,"paper").apply { writeText("old") }
        pass()
        file.writeText("new edition")
        assertThrows(IOException::class.java) { pass { if (it.done > 0) throw IOException() } }
        val old = remote.list(remote.base).single { it.name == file.name }
        val receipt = bin.stage(false,old,file.name,TrashKind.VERSION)
        val state = book.load(file.name)
        state["swap"] = receipt.id
        state["publish"] = phone.digest(file, file.length())
        book.save(file.name,state)
        assertEquals(1,pass().copied)
        assertEquals("new edition",old.file.readText())
        assertTrue(bin.items().single().committed)
        assertEquals(0,pass().conflicts)
    }

    @Test fun interruptedAfterPublishCommitsOnlyVerifiedVersion() {
        val file = File(phone.base, "paper").apply { writeText("old") }
        pass()
        file.writeText("new edition")
        assertThrows(IOException::class.java) { pass { if (it.done > 0) throw IOException() } }
        val old = remote.list(remote.base).single { it.name == file.name }
        val receipt = bin.stage(false,old,file.name,TrashKind.VERSION)
        val state = book.load(file.name)
        state["swap"] = receipt.id
        state["publish"] = phone.digest(file, file.length())
        book.save(file.name,state)
        remote.move(File(remote.base, ".isles-${state["part"]}.part"),old.file)
        val next = pass()
        assertEquals(0,next.conflicts)
        assertEquals(0,next.copied)
        assertEquals("new edition",old.file.readText())
        assertTrue(bin.items().single().committed)
        assertNull(book.load(file.name)["swap"])
    }

    @Test fun abandonsStaleLocalSelectionAndChangedTree() {
        val file = File(phone.base,"file").apply { writeText("original") }
        val fs = LocalFiles(phone.base)
        val old = fs.list(phone.base).single()
        assertTrue(file.delete())
        assertTrue(file.mkdir())
        assertThrows(IllegalArgumentException::class.java) { fs.snapshot(old) }
        val frozen = fs.snapshot(fs.list(phone.base).single())
        val child = File(file,"new").apply { writeText("new") }
        assertThrows(IllegalArgumentException::class.java) { fs.deleteSnapshot(frozen) }
        assertTrue(child.exists())
    }

    @Test fun pinnedEndpointMayNotDisappearDuringDnsLookup() {
        val seed = "tcp://key.test:11010"
        val config = MeshConfig("demo","sample","$seed\nudp://spare.test:11011","","",
            policy = MeshPolicy(secure=true,pins=mapOf(seed to "test-pin")))
        assertThrows(MeshFailure::class.java) {
            config.resolvedTargets { if (it == "key.test") emptyList() else listOf(InetAddress.getLoopbackAddress()) }
        }
    }

    @Test fun failedDavDirectoryEntriesNeverAuthorizeDelete() {
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                for (content in listOf("", "<D:response><D:href>/docs/</D:href><D:status>HTTP/1.1 403 Forbidden</D:status></D:response>",
                    "<D:response><D:href>/docs/</D:href><D:collection/></D:response><D:response><D:href>/docs/file</D:href><D:propstat><D:status>HTTP/1.1 403 Forbidden</D:status></D:propstat></D:response>")) {
                    http.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:">$content</D:multistatus>"""))
                    assertThrows(IOException::class.java) { v.eraseOne(Entry(File(v.root,"docs"),true,0,0)) }
                    assertEquals("PROPFIND",http.takeRequest().method)
                }
                assertEquals(3,http.requestCount)
            }
        }
    }

    @Test fun davVideoSeekChecksEtagAndFullPhotosNeedNoRanges() {
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                val file = File(v.root,"movie")
                val version = DavVersion()
                for ((pos,tag) in listOf("one","two").withIndex()) {
                    http.enqueue(MockResponse().setResponseCode(206).setHeader("ETag", "\"$tag\"")
                        .setHeader("Content-Range","bytes $pos-$pos/2").setBody("a"))
                    v.versionedReader(file,version).use { reader ->
                        if (pos == 0) assertEquals(1,reader.readAt(0,ByteArray(1),0,1))
                        else assertThrows(IOException::class.java) { reader.readAt(1,ByteArray(1),0,1) }
                    }
                }
                http.takeRequest()
                assertEquals("\"one\"",http.takeRequest().getHeader("If-Match"))
                val response = "photo".repeat(120000)
                http.enqueue(MockResponse().setBody(response))
                val out = ByteArrayOutputStream()
                v.photoReader(file).use { runBlocking { readPhoto(it,response.length.toLong(),false,out,{ false }) } }
                assertEquals(response,out.toString("UTF-8"))
                assertEquals(3,http.requestCount)
            }
        }
    }

    @Test fun davPutVerifiedWhenRangeIgnored() {
        val data = "abcd".repeat(16384)
        File(phone.base,"file").writeText(data)
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                fun head() = http.enqueue(MockResponse().setHeader("Content-Length",data.length))
                fun missing() = http.enqueue(MockResponse().setResponseCode(404))
                http.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"/>"""))
                missing()
                http.enqueue(MockResponse().setResponseCode(201))
                head()
                http.enqueue(MockResponse().setBody(data))
                missing()
                http.enqueue(MockResponse().setResponseCode(201))
                head()
                assertEquals(1, SyncEngine(phone,SyncFolder(v.root,v),Direction.UP,book).run().copied)
                assertEquals(listOf("PROPFIND","HEAD","PUT","HEAD","GET","HEAD","MOVE","HEAD"),
                    List(8) { http.takeRequest().method })
            }
        }
    }
}
