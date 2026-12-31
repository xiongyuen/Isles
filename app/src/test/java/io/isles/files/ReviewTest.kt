package io.isles.files

import java.io.File
import java.io.IOException
import java.util.UUID
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReviewTest {
    @get:Rule val tmp = TemporaryFolder()
    private val a by lazy { SyncFolder(tmp.newFolder("a").canonicalFile) }
    private val b by lazy { SyncFolder(tmp.newFolder("b").canonicalFile) }
    private val book by lazy { SyncBook(tmp.newFolder("book")) }
    private fun pass(progress: (Transfer) -> Unit = {}) =
        SyncEngine(a,b,Direction.BOTH,book,report = progress).run()

    @Test fun newDirectoryCannotInheritDeletionFromAFormerDirectory() {
        val left = File(a.base,"paper")
        val right = File(b.base,"paper")
        assertTrue(left.mkdir())
        pass()
        assertTrue(left.delete() && right.delete())
        left.writeText("different")
        right.writeText("different")
        pass()
        assertTrue(left.delete() && right.delete())
        assertTrue(left.mkdir())
        val next = pass()
        assertEquals(0, next.archived)
        assertTrue(left.isDirectory)
    }

    @Test fun firstTransferInterruptedThenSourceRemovedRetiresExactPart() {
        val source = File(a.base,"new.jpg").apply { writeBytes(ByteArray(1300000)) }
        assertThrows(IOException::class.java) { pass { if (it.done > 0) throw IOException("offline") } }
        val part = b.base.listFiles()!!.single()
        val trash = SyncTrash(book, TrashPolicy(), { if (it) a else b })
        assertTrue(trash.retired().isEmpty())
        assertTrue(source.delete())
        pass()
        val obsolete = trash.retired().single()
        assertEquals(".isles-${obsolete.id}.part",part.name)
        assertTrue(part.exists())
        assertEquals(1,trash.purgeRetired(listOf(obsolete)).count)
    }

    @Test fun cancelledLocalCopyNeverExposesPartialOrDeletesIndependentFile() {
        val root = LocalFiles(a.base)
        val source = File(a.base,"image.jpg").apply { writeBytes(ByteArray(400000)) }
        val dest = File(a.base,"out").apply { mkdir() }
        val target = File(dest,source.name)
        var intercepted = false
        var exposed = false
        assertThrows(IOException::class.java) {
            root.transfer(source,dest,false) {
                if (!intercepted && dest.listFiles().orEmpty().any { it.length() > 0 }) {
                    intercepted = true
                    exposed = target.exists()
                    if (exposed) require(target.delete())
                    target.writeText("another application")
                    throw IOException("stop")
                }
            }
        }
        assertTrue(intercepted)
        assertTrue("replacement was removed",target.exists())
        assertEquals("another application",target.readText())
        assertFalse(exposed)
        assertEquals(listOf(target),dest.listFiles()!!.toList())
    }

    @Test fun moveToSmbNeverErasesSourceChangedDuringVerification() {
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val file = File(a.base,"${UUID.randomUUID()}.jpg").apply { writeText("AAAA") }
        val original = a.list(a.base).single()
        var changed = false
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { smb ->
            val result = runCatching {
                SmbOperations(LocalFiles(a.base), {}).paste(original,null,smb.root,smb,true) { event ->
                    if (!changed && event.step == CopyStep.VERIFY && event.done == event.total) {
                        changed = true
                        file.writeText("BBBB")
                        check(file.setLastModified(original.modified))
                    }
                }
            }
            assertTrue(changed)
            assertTrue("new content was deleted",file.exists())
            assertEquals("BBBB",file.readText())
            assertTrue(result.isFailure)
        }
    }

    @Test fun galleryLoadsHeaderAndDataTogetherWhileGridStopsAtHeader() {
        val content = ByteArray(1024*1024) { (it%119).toByte() }
        val started = java.util.concurrent.CountDownLatch(1)
        val read = java.util.concurrent.atomic.AtomicInteger()
        val input = object : RemoteReader {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
                if (pos > 0) started.countDown()
                read.addAndGet(count)
                content.copyInto(dest,offset,pos.toInt(),pos.toInt()+count)
                return count
            }
            override fun close() = Unit
        }
        val output = java.io.ByteArrayOutputStream()
        kotlinx.coroutines.runBlocking {
            assertTrue(readPhoto(input,content.size.toLong(),true,output,{ true }))
            assertEquals(65536,read.getAndSet(0))
            assertFalse(readPhoto(input,content.size.toLong(),true,output,{
                assertEquals(65536,it.size)
                assertTrue(started.await(3,java.util.concurrent.TimeUnit.SECONDS))
                true
            }, fullImage = true))
        }
        assertEquals(content.size,read.get())
        assertArrayEquals(content,output.toByteArray())
    }

    @Test fun playbackRejectsChangedLengthAndUnexpectedEnd() {
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                val entry = Entry(File(v.root,"old.mp4"),false,12,0)
                http.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes 0-3/15").setBody("data"))
                http.enqueue(MockResponse().setResponseCode(416))
                VideoInput(v,entry).use { input ->
                    for (pos in listOf(0L,5L)) {
                        input.range(pos,-1).use { reader ->
                            assertThrows(IOException::class.java) { reader.readAt(pos,ByteArray(4),0,4) }
                        }
                    }
                }
            }
        }
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { smb ->
            val source = tmp.newFile("clip.mp4").apply { writeText("abcdef") }
            val target = File(smb.root,"${UUID.randomUUID()}.mp4")
            smb.upload(source,target) {}
            val stale = Entry(target,false,4,0)
            VideoInput(smb,stale).use { input ->
                input.range(0,-1).use { range ->
                    assertThrows(IOException::class.java) { range.readAt(0L, ByteArray(4),0,4) }
                }
            }
        }
    }

    @Test fun webDavCancelledDownloadDoesNotExposePartialOrRemoveOtherWritersFile() {
        val fs = LocalFiles(a.base)
        val dest = File(fs.root,"doc.txt")
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                val content = "a".repeat(512000)
                http.enqueue(MockResponse().setBody(content))
                val entry = Entry(File(v.root,dest.name),false,content.length.toLong(),0)
                assertThrows(IOException::class.java) {
                    v.download(entry,fs,fs.root) {
                        if (fs.root.listFiles().orEmpty().any { it.length() > 0 }) {
                            assertFalse(dest.exists())
                            dest.writeText("other")
                            throw IOException("stop")
                        }
                    }
                }
                assertEquals("other",dest.readText())
                assertEquals(listOf(dest),fs.root.listFiles()!!.toList())
            }
        }
    }

    @Test fun smbDeleteChecksTheChildrenFromBeforeConfirmation() {
        assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { smb ->
            val dir = File(smb.root, UUID.randomUUID().toString())
            smb.mkdir(dir)
            val item = smb.list(smb.root).single { it.file == dir }
            val operations = SmbOperations(LocalFiles(a.base)) {}
            val selection = operations.snapshot(item,smb)
            val child = File(dir,"new.txt")
            smb.upload(tmp.newFile("new.txt").apply { writeText("keep") },child) {}
            assertThrows(IllegalArgumentException::class.java) { operations.delete(smb,item,selection) }
            assertEquals(4L,smb.syncStat(child)!!.size)
        }
    }

    private fun xml(content: String) = MockResponse().setResponseCode(207)
        .setBody("""<D:multistatus xmlns:D="DAV:">$content</D:multistatus>""")

    @Test fun missingCollectionDoesNotAuthorizeArchivingAnApparentlyEmptyDirectory() {
        MockWebServer().use { http ->
            http.enqueue(xml(""))
            http.enqueue(MockResponse().setResponseCode(500))
            DavVolume(http.url("/").toString(),"","").use { v ->
                val side = SyncFolder(v.root, v)
                val trash = SyncTrash(book, TrashPolicy(), { side })
                val folder = Entry(File(v.root, "photos"), true, 0, 0)
                assertThrows(IOException::class.java) {
                    trash.stage(false, folder, "photos", TrashKind.DELETED, setOf(folder))
                }
                assertEquals("/photos/", http.takeRequest().path)
                assertEquals(1, http.requestCount)
            }
        }
    }

    @Test fun webDavGlobalErrorDoesNotAuthorizeRecursiveDelete() {
        MockWebServer().use { http ->
            http.enqueue(xml("""<D:response><D:href>/photos/</D:href><D:collection/></D:response>
                <D:error><D:number-of-matches-within-limits/></D:error>"""))
            http.enqueue(MockResponse().setResponseCode(204))
            DavVolume(http.url("/").toString(),"","").use { v ->
                val result = runCatching { v.eraseOne(Entry(File(v.root,"photos"),true,0,0)) }
                assertEquals("PROPFIND",http.takeRequest().method)
                assertEquals(1,http.requestCount)
                assertTrue(result.isFailure)
            }
        }
    }

    @Test fun webDavResumeUsesThePrefixVersionForTheNextRange() {
        val size = 1048577
        MockWebServer().use { http ->
            fun list() = http.enqueue(xml("""<D:response><D:href>/item</D:href>
                <D:getcontentlength>$size</D:getcontentlength></D:response>"""))
            fun range(pos: Int, data: String, tag: String) = http.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range","bytes $pos-${pos+data.length-1}/$size")
                .setHeader("ETag","\"$tag\"").setBody(data))
            fun download(stop: Boolean) = DavVolume(http.url("/").toString(),"","").use { v ->
                SyncEngine(a,SyncFolder(v.root,v),Direction.DOWN,book,report = {
                    if (stop && it.done > 0) throw IOException("offline")
                }).run()
            }
            val head = "a".repeat(size-1)
            list()
            range(0,head,"first")
            assertThrows(IOException::class.java) { download(true) }
            list()
            range(0,head,"first")
            range(size-1,"b","second")
            http.enqueue(MockResponse().setHeader("Content-Length",size))
            val result = runCatching { download(false) }
            assertFalse("mixed versions were published",File(a.base,"item").exists())
            assertTrue(result.exceptionOrNull() is IOException)
            assertEquals("\"first\"",List(5) { http.takeRequest() }.last().getHeader("If-Match"))
        }
    }
}
