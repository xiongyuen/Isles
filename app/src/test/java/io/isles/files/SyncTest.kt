package io.isles.files

import java.io.File
import java.io.IOException
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SyncTest {
    @get:Rule val space = TemporaryFolder()
    private val a by lazy { space.newFolder("phone").canonicalFile }
    private val b by lazy { space.newFolder("remote").canonicalFile }
    private val log by lazy { space.newFolder("book") }
    private val meg = 1024 * 1024
    private fun trash(base: File) = File(base,".isles-trash").listFiles()!!.toList()
    private fun engine(mode: Direction = Direction.BOTH, progress: (Transfer) -> Unit = {}) =
        SyncEngine(SyncFolder(a), SyncFolder(b), mode, SyncBook(log), report = progress)

    @Test fun survivesRestartAndSkipsFinishedFiles() {
        val data = ByteArray(meg * 3 + 123) { (it % 119).toByte() }
        File(a,"a.txt").writeText("done")
        File(a,"b.mp4").writeBytes(data)
        assertThrows(IOException::class.java) {
            engine { if (it.done == meg * 2L) throw IOException("断网") }.run()
        }
        assertFalse(File(b,"b.mp4").exists())
        assertEquals(meg * 2L, b.listFiles()!!.single { it.extension == "part" }.length())
        val result = engine().run()
        assertEquals(2L * meg, result.resumed)
        assertEquals(meg + 123L, result.written)
        assertEquals(1, result.skipped)
        assertArrayEquals(data, File(b,"b.mp4").readBytes())
        assertEquals(0, engine().run().written)
    }

    @Test fun downloadAndCorruptPart() {
        val data = ByteArray(meg + 333) { 11 }
        File(b,"camera.jpg").writeBytes(data)
        assertThrows(IOException::class.java) {
            engine(Direction.DOWN) { if (it.done == meg.toLong()) throw IOException() }.run()
        }
        a.listFiles()!!.single().appendText("bad")
        val result = engine(Direction.DOWN).run()
        assertEquals(0L, result.resumed)
        assertArrayEquals(data, File(a,"camera.jpg").readBytes())
    }

    @Test fun changesAndDeleteVersusEditKeepSurvivorAsConflict() {
        val left = File(a,"工作/笔记.txt").apply { parentFile!!.mkdir(); writeText("1") }
        val right = File(b,"工作/笔记.txt")
        engine().run()
        right.writeText("second")
        engine().run()
        assertEquals("second", left.readText())
        left.writeText("third")
        right.writeText("another version")
        assertEquals(1,engine().run().conflicts)
        assertEquals("third",left.readText())
        assertEquals("another version",right.readText())
        assertTrue(left.delete())
        assertEquals(1,engine().run().conflicts)
        assertFalse(left.exists())
        assertEquals("another version",right.readText())
    }

    @Test fun backupRemembersDeletedTargetsAndOnlyUploadsNewPaths() {
        val src = File(a, "Camera/day/photo.jpg").apply { parentFile!!.mkdirs(); writeText("original") }
        val dst = File(b, "Camera/day/photo.jpg")
        assertEquals(1, engine(Direction.ADD).run().copied)
        assertTrue(dst.delete())
        assertEquals(1, engine(Direction.ADD).run().keptMissing)
        assertFalse(dst.exists())
        assertEquals("original", src.readText())
        src.writeText("new revision under same name")
        assertTrue(File(b, "Camera").deleteRecursively())
        assertEquals(0, engine(Direction.ADD).run().copied)
        assertFalse(File(b, "Camera").exists())
        File(src.parentFile, "new.jpg").writeText("new path")
        assertEquals(1, engine(Direction.ADD).run().copied)
        assertEquals("new path", File(dst.parentFile, "new.jpg").readText())
        assertFalse(dst.exists())
    }

    @Test fun uploadRestoresMissingTargetsEvenWhenSourceIsUnchanged() {
        val src = File(a, "doc").apply { writeText("one") }
        val dst = File(b, "doc")
        engine(Direction.UP).run()
        assertTrue(dst.delete())
        assertEquals(1, engine(Direction.UP).run().copied)
        assertEquals("one",dst.readText())
        assertEquals(0, engine(Direction.UP).run().written)
        src.writeText("second revision")
        assertEquals(1, engine(Direction.UP).run().copied)
        assertEquals("second revision", dst.readText())
        assertTrue(src.delete())
        engine(Direction.UP).run()
        assertTrue(dst.exists())
    }

    @Test fun uploadRecreatesMissingTreeAndResumesRefill() {
        val src = File(a,"camera/month/movie.mp4").apply {
            parentFile!!.mkdirs()
            writeBytes(ByteArray(meg * 2 + 109) { (it % 131).toByte() })
        }
        File(a,"camera/empty").mkdir()
        engine(Direction.UP).run()
        assertTrue(File(b,"camera").deleteRecursively())
        assertThrows(IOException::class.java) {
            engine(Direction.UP) { if (it.done > 0L) throw IOException("offline") }.run()
        }
        val next = engine(Direction.UP).run()
        assertEquals(meg.toLong(), next.resumed)
        assertArrayEquals(src.readBytes(), File(b,"camera/month/movie.mp4").readBytes())
        assertTrue(File(b,"camera/empty").isDirectory)
        assertEquals(0L,engine(Direction.UP).run().written)
    }

    @Test fun downloadRespectsTargetDeletionAndSourceDeletionIsOptional() {
        val src = File(b, "music").apply { writeText("recording") }
        val dst = File(a, "music")
        engine(Direction.DOWN).run()
        assertTrue(dst.delete())
        assertEquals(1, engine(Direction.DOWN).run().keptMissing)
        src.appendText(" changed")
        fun mirror() = SyncEngine(SyncFolder(a), SyncFolder(b), Direction.DOWN, SyncBook(log),
            propagateDeletes = true).run()
        assertEquals(1, mirror().copied)
        assertTrue(src.delete())
        assertEquals(1, mirror().archived)
        assertFalse(dst.exists())
        assertEquals("recording changed", trash(a).single().readText())
    }

    @Test fun twoWayDeleteArchivesOnceAndAllowsRecreation() {
        val first = File(a, "photo.jpg").apply { writeText("camera") }
        val second = File(b, "note.txt").apply { writeText("server") }
        assertEquals(2, engine().run().copied)
        assertTrue(File(b, first.name).delete())
        assertTrue(File(a, second.name).delete())
        val result = engine().run()
        assertEquals(2, result.archived)
        assertEquals(0, result.copied)
        assertFalse(first.exists())
        assertFalse(second.exists())
        assertEquals("camera", trash(a).single().readText())
        assertEquals("server", trash(b).single().readText())
        assertEquals(0, engine().run().archived)
        first.writeText("created again")
        assertEquals(1, engine().run().copied)
        assertEquals("created again", File(b, first.name).readText())
    }

    @Test fun directoryDeleteArchivesOnlyUnchangedTrees() {
        val f = File(a, "相机/2026/x.jpg").apply { parentFile!!.mkdirs(); writeText("photo") }
        val g = File(a, "other/note").apply { parentFile!!.mkdirs(); writeText("note") }
        File(a, "empty").mkdir()
        engine().run()
        assertTrue(File(b,"相机").deleteRecursively())
        assertTrue(File(b,"empty").delete())
        assertTrue(File(b,"other").deleteRecursively())
        File(a, "other/new").writeText("keep")
        val result = engine().run()
        assertEquals(2, result.archived)
        assertEquals(1, result.conflicts)
        assertFalse(f.exists())
        assertFalse(File(b, "相机").exists())
        assertTrue(g.exists())
        assertFalse(File(b,"other").exists())
        assertEquals("photo",File(trash(a).single { it.name.endsWith("-相机") },"2026/x.jpg").readText())
    }

    @Test fun oldCheckpointAndModeChangeCannotDeletePhoneBackup() {
        val src = File(a, "only").apply { writeText("phone") }
        SyncBook(log).save("only", java.util.Properties().apply {
            setProperty("local", "5:${src.lastModified()}")
            setProperty("remote", "5:100")
        })
        assertEquals(1, engine(Direction.ADD).run().keptMissing)
        assertEquals(1, engine().run().keptMissing)
        assertTrue(src.exists())
        assertFalse(File(b,"only").exists())
        File(b,"only").writeText("phone")
        engine().run()
        engine(Direction.UP).run()
        assertTrue(File(b,"only").delete())
        assertEquals(0, engine().run().archived)
        assertTrue(src.exists())
    }

    @Test fun bothRemovedThenSameVersionRecreatedStartsFresh() {
        val file = File(a,"f").apply { writeText("copy") }
        val time = file.lastModified()
        engine().run()
        assertTrue(file.delete())
        assertTrue(File(b,"f").delete())
        engine().run()
        file.writeText("copy")
        file.setLastModified(time)
        assertEquals(1, engine().run().copied)
        assertTrue(file.exists())
    }

    @Test fun interruptedScanAndConcurrentRecreationBlockDeletion() {
        val file = File(a,"a.txt").apply { writeText("keep") }
        File(a,"z").mkdir()
        engine().run()
        val other = File(b,file.name)
        assertTrue(other.delete())
        assertThrows(IOException::class.java) {
            engine { if (it.path == "z/") throw IOException("offline") }.run()
        }
        assertTrue(file.exists())
        val result = engine { if (it.note == "核对删除") other.writeText("reappeared") }.run()
        assertEquals(1, result.conflicts)
        assertEquals("keep", file.readText())
        assertEquals("reappeared", other.readText())
    }

    @Test fun deletionChecksContentsEvenWhenModifiedTimeAndLengthAreUnchanged() {
        val src = File(a,"same.txt").apply { writeText("before") }
        val dst = File(b,src.name)
        engine().run()
        val timestamp = dst.lastModified()
        dst.writeText("edited")
        assertTrue(dst.setLastModified(timestamp))
        assertTrue(src.delete())
        assertEquals(1, engine().run().conflicts)
        assertEquals("edited",dst.readText())
        assertFalse(src.exists())
    }

    @Test fun optionalOneWayDeletionAffectsOnlyTheTarget() {
        val first = File(a,"first").apply { writeText("a") }
        val second = File(a,"second").apply { writeText("b") }
        fun pass() = SyncEngine(SyncFolder(a), SyncFolder(b), Direction.UP, SyncBook(log),
            propagateDeletes = true).run()
        assertEquals(2, pass().copied)
        assertTrue(first.delete())
        assertTrue(File(b,second.name).delete())
        assertEquals(1,pass().archived)
        assertTrue(second.exists())
        assertFalse(File(b,first.name).exists())
        assertEquals("b",File(b,second.name).readText())
    }

    @Test fun disabledDeletionNeverRemovesOrRepopulates() {
        val first = File(a,"first").apply { writeText("a") }
        fun pass() = SyncEngine(SyncFolder(a), SyncFolder(b), Direction.BOTH, SyncBook(log),
            propagateDeletes = false).run()
        pass()
        assertTrue(File(b,first.name).delete())
        assertEquals(1,pass().keptMissing)
        assertTrue(first.exists())
        assertFalse(File(b,first.name).exists())
    }

    @Test fun smbDeletionAcrossReconnects() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val file = File(a,"phone.txt").apply { writeText("phone") }
        val folder = "sync-deletes"
        fun run(mode: Direction) = SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
            val base = v.child(v.root, folder)
            if (v.list(v.root).none { it.file == base }) v.mkdir(base)
            SyncEngine(SyncFolder(a), SyncFolder(base,v),mode,SyncBook(log)).run()
        }
        fun removeServerCopy() = SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
            v.deleteOne(v.list(File(v.root, folder)).single { it.name == file.name })
        }
        assertEquals(1, run(Direction.ADD).copied)
        removeServerCopy()
        assertEquals(1, run(Direction.ADD).keptMissing)
        assertEquals(1, run(Direction.UP).copied)
        removeServerCopy()
        assertEquals(1, run(Direction.UP).copied)
        assertEquals(0L, run(Direction.UP).written)
        assertEquals(0, run(Direction.BOTH).copied)
        removeServerCopy()
        assertEquals(1, run(Direction.BOTH).archived)
        assertFalse(file.exists())
        File(a,"new/child").apply { parentFile!!.mkdir(); writeText("tree") }
        assertEquals(1,run(Direction.BOTH).copied)
        assertTrue(File(a,"new").deleteRecursively())
        assertEquals(1,run(Direction.BOTH).archived)
        assertEquals(0,run(Direction.BOTH).copied)
    }

    @Test fun newSourceRejectsOldCheckpoint() {
        val f = File(a,"demo.mov").apply { writeBytes(ByteArray(2 * meg)) }
        assertThrows(IOException::class.java) { engine { if(it.done > 0) throw IOException() }.run() }
        f.writeText("updated")
        assertEquals(0L, engine().run().resumed)
        assertEquals("updated",File(b,f.name).readText())
    }

    @Test fun destinationEditedDuringTransferIsNeverOverwritten() {
        val src = File(a,"note.txt").apply { writeText("one") }
        engine().run()
        val dst = File(b,src.name)
        src.writeText("modified at source")
        assertThrows(IllegalArgumentException::class.java) {
            engine { if (it.done > 0) dst.writeText("edited at destination") }.run()
        }
        assertEquals("edited at destination",dst.readText())
        assertEquals(1,engine().run().conflicts)
    }

    @Test fun undoableUpdateKeepsOldContent() {
        val src = File(a,"paper.pdf").apply { writeText("one") }
        engine(Direction.UP).run()
        src.writeText("updated")
        engine(Direction.UP).run()
        assertEquals("updated",File(b,src.name).readText())
        assertEquals("one",trash(b).single().readText())
        assertEquals(0,engine().run().copied)
    }

    @Test fun backupDoesNotOverwriteOrDownload() {
        File(b,"keep").writeText("first")
        File(b,"server").writeText("remote")
        File(a,"keep").writeText("changed")
        File(a,"zero").createNewFile()
        engine(Direction.ADD).run()
        assertEquals("first",File(b,"keep").readText())
        assertTrue(File(b,"zero").exists())
        assertFalse(File(a,"server").exists())
    }

    @Test fun webDavIncompleteListingAndPermissionFailureAreNotDeletions() {
        val file = File(a, "item").apply { writeText("keep") }
        MockWebServer().use { http ->
            fun listing(present: Boolean) {
                val entry = if (present) "<D:response><D:href>/item</D:href><D:getcontentlength>4</D:getcontentlength></D:response>" else ""
                http.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:">$entry</D:multistatus>"""))
            }
            fun run() = DavVolume(http.url("/").toString(), "", "").use { v ->
                SyncEngine(SyncFolder(a), SyncFolder(v.root, v), Direction.BOTH, SyncBook(log)).run()
            }
            listing(true)
            http.enqueue(MockResponse().setBody("keep"))
            run()
            listing(false)
            http.enqueue(MockResponse().setHeader("Content-Length", 4))
            assertEquals(1, run().conflicts)
            assertTrue(file.exists())
            listing(false)
            http.enqueue(MockResponse().setResponseCode(403))
            assertThrows(IOException::class.java) { run() }
            assertTrue(file.exists())
            listing(false)
            http.enqueue(MockResponse().setResponseCode(404))
            assertEquals(1, run().archived)
            assertFalse(file.exists())
            assertEquals("keep",trash(a).single().readText())
        }
    }

    @Test fun webDavDeletionUsesRecoverableMoveWithoutOverwrite() {
        val file = File(a, "item").apply { writeText("copy") }
        MockWebServer().use { http ->
            fun run() = DavVolume(http.url("/").toString(), "", "").use { v ->
                SyncEngine(SyncFolder(a), SyncFolder(v.root, v), Direction.BOTH, SyncBook(log)).run()
            }
            val xml = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/item</D:href>
                <D:getcontentlength>4</D:getcontentlength></D:response></D:multistatus>"""
            http.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            http.enqueue(MockResponse().setBody("copy"))
            run()
            assertTrue(file.delete())
            http.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            http.enqueue(MockResponse().setHeader("Content-Length",4))
            http.enqueue(MockResponse().setBody("copy"))
            http.enqueue(MockResponse().setHeader("Content-Length",4))
            http.enqueue(MockResponse().setBody("copy"))
            http.enqueue(MockResponse().setResponseCode(207).setBody(xml))
            http.enqueue(MockResponse().setResponseCode(201))
            http.enqueue(MockResponse().setResponseCode(201))
            assertEquals(1, run().archived)
            val move = List(10) { http.takeRequest() }.last()
            assertEquals("MOVE",move.method)
            assertEquals("F",move.getHeader("Overwrite"))
            assertTrue(move.getHeader("Destination")!!.contains("/.isles-trash/"))
        }
    }

    @Test fun davDownloadRangeResumeAcrossSessions() {
        MockWebServer().use { http ->
            val bytes = ByteArray(meg + 37) { (it % 113).toByte() }
            val body = """<D:multistatus xmlns:D="DAV:"><D:response><D:href>/pic.jpg</D:href>
                <D:getcontentlength>${bytes.size}</D:getcontentlength></D:response></D:multistatus>"""
            fun range(start:Int, len:Int) {
                http.enqueue(MockResponse().setResponseCode(206).setHeader("Content-Range","bytes $start-${start+len-1}/${bytes.size}")
                    .setBody(okio.Buffer().write(bytes,start,len)))
            }
            http.enqueue(MockResponse().setResponseCode(207).setBody(body))
            range(0, meg)
            http.enqueue(MockResponse().setResponseCode(207).setBody(body))
            range(0,meg)
            range(meg,37)
            http.enqueue(MockResponse().setHeader("Content-Length",bytes.size))
            fun pass(stop: Boolean) = DavVolume(http.url("/").toString(),"","").use { v ->
                SyncEngine(SyncFolder(a),SyncFolder(v.root,v),Direction.DOWN,SyncBook(log),
                    report={ if(stop && it.done > 0) throw IOException() }).run()
            }
            assertThrows(IOException::class.java) { pass(true) }
            assertEquals(37L,pass(false).written)
            assertArrayEquals(bytes, File(a,"pic.jpg").readBytes())
            assertEquals("bytes=$meg-${meg+36}",List(6){ http.takeRequest() }[4].getHeader("Range"))
        }
    }

    @Test fun smbUploadResumesAndRenamesStagingFile() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val bytes = ByteArray(2*meg + 149) { (it % 79).toByte() }
        val src = File(a,"large.bin").apply { writeBytes(bytes) }
        SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
            fun pass(stop:Boolean) = SyncEngine(SyncFolder(a),SyncFolder(v.root,v),Direction.UP,SyncBook(log),
                report={ if(stop && it.done > 0) throw IOException("simulated interruption") }).run()
            assertEquals("simulated interruption", assertThrows(IOException::class.java) { pass(true) }.message)
            val res = pass(false)
            assertEquals(meg.toLong(),res.resumed)
            assertEquals(meg + 149L,res.written)
            val copy = java.io.ByteArrayOutputStream()
            v.read(File(v.root,src.name),copy) {}
            assertArrayEquals(bytes,copy.toByteArray())
        }
    }

    @Test fun webDavAppendAcrossSessions() = davUploads(true)
    @Test fun webDavIgnoringOffsetFallsBackSafely() = davUploads(false)

    private fun davUploads(append: Boolean) {
        val payload = ByteArray(meg+5678) { (it%73).toByte() }
        File(a,"movie.mp4").writeBytes(payload)
        val files = java.util.concurrent.ConcurrentHashMap<String,ByteArray>()
        val offsets = java.util.concurrent.CopyOnWriteArrayList<Long>()
        MockWebServer().use { http ->
            http.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(req: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                    val path = req.path!!
                    val data = files[path]
                    val res = MockResponse()
                    return when(req.method) {
                        "PROPFIND" -> res.setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"/>""")
                        "HEAD" -> if (data==null) res.setResponseCode(404) else res.setHeader("Content-Length",data.size)
                        "PUT" -> {
                            val offset = req.getHeader("Content-Range")?.substringAfter("bytes ")?.substringBefore("-")?.toLong() ?: 0L
                            if (!path.contains("probe")) offsets.add(offset)
                            val bytes=req.body.readByteArray()
                            if (append && offset>0) {
                                if (data == null || data.size.toLong()!=offset) return res.setResponseCode(409)
                                files[path]=data+bytes
                            } else files[path]=bytes
                            res.setResponseCode(201)
                        }
                        "GET" -> {
                            val pair=req.getHeader("Range")!!.substringAfter("=").split("-").map { it.toInt() }
                            res.setResponseCode(206).setHeader("Content-Range","bytes ${pair[0]}-${pair[1]}/${data!!.size}")
                                .setBody(okio.Buffer().write(data,pair[0],pair[1]-pair[0]+1))
                        }
                        "DELETE" -> { files.remove(path); res.setResponseCode(204) }
                        "MOVE" -> {
                            if (req.getHeader("Overwrite")!="F") return res.setResponseCode(400)
                            files[java.net.URI(req.getHeader("Destination")!!).path]=files.remove(path)!!
                            res.setResponseCode(201)
                        }
                        else -> res.setResponseCode(405)
                    }
                }
            }
            fun pass(stop:Boolean) = DavVolume(http.url("/").toString(),"","").use { v ->
                SyncEngine(SyncFolder(a),SyncFolder(v.root,v),Direction.UP,SyncBook(log),
                    report={ if(stop && it.done>0) throw IOException("offline") }).run()
            }
            if (append) {
                assertThrows(IOException::class.java) { pass(true) }
                assertEquals(5678L,pass(false).written)
                assertEquals(listOf(0L,meg.toLong()),offsets)
            } else {
                assertEquals(1,pass(false).whole)
                assertEquals(listOf(0L),offsets)
            }
            assertArrayEquals(payload,files["/movie.mp4"])
        }
    }
}
