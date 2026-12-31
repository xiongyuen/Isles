package io.isles.files

import java.io.File
import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer

class TrashTest {
    @get:Rule val space = TemporaryFolder()
    private val a by lazy { space.newFolder("phone").canonicalFile }
    private val b by lazy { space.newFolder("server").canonicalFile }
    private val db by lazy { space.newFolder("book") }
    private val day = 86400000L
    private var now = 2_000_000_000_000L
    private fun bin(policy: TrashPolicy = TrashPolicy()) = SyncTrash(SyncBook(db), policy,
        { SyncFolder(if (it) a else b) }, now = { now })
    private fun put(name: String, onPhone: Boolean, kind: TrashKind, text: String = "1234"): TrashItem {
        val side = if (onPhone) a else b
        val f = File(side, name).apply { writeText(text); setLastModified(1000L) }
        val entry = SyncFolder(side).list(side).single { it.file == f }
        val trash = bin()
        trash.commit(trash.stage(onPhone,entry,name,kind))
        return trash.items().first { it.path == name }
    }
    private fun pass(policy: TrashPolicy = TrashPolicy()) =
        SyncEngine(SyncFolder(a),SyncFolder(b),Direction.BOTH,SyncBook(db),trashPolicy=policy).run()

    @Test fun defaultCountsSevenDaysFromReceiptNotFileDate() {
        assertEquals(5 * GIB, TrashPolicy().limit)
        put("old.txt",true,TrashKind.DELETED)
        now += 7 * day - 1
        assertEquals(0,bin().purge().count)
        now++
        assertEquals(1,bin().purge().count)
        assertTrue(bin().items().isEmpty())
        assertTrue(File(a,".isles-trash").listFiles()!!.isEmpty())
    }

    @Test fun independentRetentionAndCombinedQuotaOldestFirst() {
        val oldest = put("one",false,TrashKind.VERSION)
        now++
        put("two",true,TrashKind.DELETED)
        now++
        val last = put("three",false,TrashKind.VERSION)
        val limited = bin(TrashPolicy(limit=8))
        assertEquals(listOf(oldest),limited.candidates())
        assertEquals(4L,limited.purge().bytes)
        now += day
        assertEquals(1,bin(TrashPolicy(deletedDays=1,versionDays=7)).purge().count)
        assertEquals(listOf(last),bin().items())
        assertEquals(1,bin(TrashPolicy(limit=3)).purge().count)
    }

    @Test fun historyRestoresUnderNewNameAndNeverOverwrites() {
        val original = File(a,"report.txt").apply { writeText("old") }
        pass()
        original.writeText("new content")
        pass()
        val record = bin().items().single()
        assertEquals(TrashKind.VERSION,record.kind)
        assertFalse(record.phone)
        val restored = bin().restore(record)
        assertNotEquals(original.name,restored)
        assertEquals("old",File(b,restored).readText())
        assertEquals("new content",File(b,original.name).readText())
        assertTrue(bin().items().isEmpty())
    }

    @Test fun restoreDirectoryAfterRestartThenClearOnlyOwnedEntries() {
        val f = File(a,"相册/一月/item").apply { parentFile!!.mkdirs(); writeText("abc") }
        pass()
        assertTrue(File(b,"相册").deleteRecursively())
        pass()
        val receipt = bin().items().single()
        assertEquals(3L,receipt.size)
        assertTrue(receipt.folder)
        assertEquals("相册",bin().restore(receipt))
        assertEquals("abc",f.readText())
        pass()
        assertTrue(File(b,"相册").deleteRecursively())
        pass()
        val other = File(a,".isles-trash/leave-me").apply { writeText("unrelated") }
        val trash = bin()
        assertEquals(1,trash.purge(trash.items()).count)
        assertEquals("unrelated",other.readText())
        assertTrue(trash.items().isEmpty())
        assertEquals(listOf(other),other.parentFile!!.listFiles()!!.toList())
    }

    @Test fun disabledMeansNoDeletedOrUpdatedCopies() {
        val off = TrashPolicy(enabled=false)
        val src = File(a,"doc").apply { writeText("old") }
        pass(off)
        src.writeText("updated")
        pass(off)
        assertEquals(listOf("doc"),b.list()!!.toList())
        assertTrue(src.delete())
        assertEquals(1,pass(off).archived)
        assertTrue(b.listFiles()!!.isEmpty())
        assertTrue(bin().items().isEmpty())
    }

    @Test fun offlineServerKeepsItsReceiptAndLocalCleanupCanProceed() {
        put("local",true,TrashKind.DELETED)
        val remote = put("remote",false,TrashKind.VERSION)
        now += 8*day
        val offline = SyncTrash(SyncBook(db),TrashPolicy(),{
            if (it) SyncFolder(a) else throw java.io.IOException("offline")
        },now = { now })
        val result = offline.purge()
        assertEquals(1,result.count)
        assertEquals(listOf("offline"),result.failures)
        assertEquals(listOf(remote),offline.items())
        assertEquals(1,bin().purge().count)
    }

    @Test fun refreshDropsOnlyConfirmedMissingCopies() {
        val receipt = put("backed-up",true,TrashKind.VERSION)
        val good = put("present",false,TrashKind.VERSION)
        assertTrue(File(a,".isles-trash/${receipt.storedName}").delete())
        assertEquals(1, bin().inspect().removed)
        assertEquals(listOf(good),bin().items())
    }

    @Test fun clearingTwoTrackedPhotosReportsThreeLeftoversAndNoAutomaticDeletion() {
        val names = listOf("old1.jpg","old2.jpg","old3.jpg")
        val old = names.map { put(it, false, TrashKind.DELETED, "photo") }
        old.forEach { TrashIndex(SyncBook(db)).remove(it) }
        put("current1.jpg", false, TrashKind.DELETED)
        put("current2.jpg", false, TrashKind.DELETED)
        val trash = bin()
        val before = trash.inspect()
        assertEquals(5,before.bins.single { !it.phone }.count)
        assertEquals(23L,before.bins.single { !it.phone }.bytes)
        assertEquals(2,trash.purge(trash.items()).count)
        val after = trash.inspect()
        assertFalse(after.empty)
        assertTrue(trash.items().isEmpty())
        assertEquals(names.sorted(),after.pending.map { it.name }.sorted())
        assertEquals(15L,after.bins.sumOf { it.bytes })
        now += 100 * day
        assertEquals(0,bin(TrashPolicy(limit=1)).purge().count)
        val existing = File(b,"old1.jpg").apply { writeText("keep") }
        val restored = trash.restoreUntracked(after.pending.single { it.name == existing.name })
        assertEquals("keep",existing.readText())
        assertEquals("photo",File(b,restored).readText())
        val pending = bin().inspect().pending
        assertEquals(2,pending.size)
        assertEquals(1,bin().purgeUntracked(listOf(pending.first())).count)
        assertEquals(listOf(pending.last()),bin().inspect().pending)
        assertEquals(1,bin().purgeUntracked(listOf(pending.last())).count)
        assertTrue(bin().inspect().empty)
    }

    @Test fun threeTasksSharingPhoneProtectEachOthersReceiptsAndInterruptedTransfers() {
        val shared = SyncFolder(a)
        val second = SyncBook(space.newFolder("task2"))
        val third = SyncBook(space.newFolder("task3"))
        fun stage(book: SyncBook, name: String): TrashItem {
            File(a,name).writeText("shared")
            val entry = shared.list(a).single { it.name == name }
            val other = SyncTrash(book,TrashPolicy(),{ shared })
            return other.stage(true,entry,name,TrashKind.VERSION)
        }
        val done = stage(second,"owned.jpg")
        TrashIndex(second).save(done.copy(committed = true))
        val interrupted = stage(third,"interrupted.jpg")
        val mine = put("my.jpg",true,TrashKind.DELETED)
        val escaped = put("missing.jpg",true,TrashKind.DELETED)
        TrashIndex(SyncBook(db)).remove(escaped)
        val root = File(a,".isles-trash")
        val foreign = File(root,"manual.jpg").apply { writeText("manual") }
        val task = SyncTrash(SyncBook(db),TrashPolicy(),{ if (it) shared else SyncFolder(b) },
            otherClaims = { TrashIndex(second).reservedIds() + TrashIndex(third).reservedIds() })
        val audit = task.inspect()
        assertEquals(3, audit.bins.first().protectedCount)
        assertEquals("missing.jpg",audit.pending.single().name)
        assertEquals(1,task.purge(listOf(mine)).count)
        assertEquals(1,task.purgeUntracked(audit.pending).count)
        assertFalse(task.inspect().empty)
        assertEquals(setOf(foreign.name, done.storedName, interrupted.storedName),root.list()!!.toSet())
    }

    @Test fun reviewRejectsChangedReclaimedOrForgedCopies() {
        val item = put("original",false,TrashKind.VERSION)
        val index = TrashIndex(SyncBook(db))
        index.remove(item)
        val trash = bin()
        val selected = trash.inspect().pending.single()
        val actual = File(b,".isles-trash/${item.storedName}")
        index.save(item.copy(committed = false))
        assertEquals(0, trash.purgeUntracked(listOf(selected)).count)
        assertThrows(IllegalArgumentException::class.java) { trash.restoreUntracked(selected) }
        assertTrue(trash.inspect().pending.isEmpty())
        index.remove(item)
        val foreign = File(b,"keep").apply { writeText("not a trash file") }
        assertEquals(0,trash.purgeUntracked(listOf(selected.copy(storedName="../keep"))).count)
        assertTrue(foreign.exists())
        actual.appendText("modified")
        assertEquals(0,trash.purgeUntracked(listOf(selected)).count)
        assertThrows(IllegalArgumentException::class.java) { trash.restoreUntracked(selected) }
        assertTrue(actual.exists())
        val newOwner = SyncTrash(SyncBook(db),TrashPolicy(),{ SyncFolder(if (it) a else b) },
            otherClaims = { setOf(item.id) })
        assertEquals(0,newOwner.purgeUntracked(trash.inspect().pending).count)
        assertTrue(actual.exists())
    }

    @Test fun untrackedTreesAreRecheckedAndNestedBinsAreProtected() {
        val container = File(b,".isles-trash/${UUID.randomUUID()}-folder").apply { mkdirs() }
        File(container,"item").writeText("old")
        val copy = bin().inspect().pending.single()
        assertTrue(copy.folder)
        assertEquals(3L,copy.size)
        val late = File(container,"late").apply { writeText("added") }
        assertEquals(0,bin().purgeUntracked(listOf(copy)).count)
        assertTrue(late.exists())
        val nested = File(container,".isles-trash").apply { mkdir() }
        assertTrue(bin().inspect().pending.isEmpty())
        assertTrue(nested.exists())
    }

    @Test fun emptyIndexOfflineIsNotAnEmptyTrashAndNeverCreatesBins() {
        val offline = SyncTrash(SyncBook(db),TrashPolicy(),{
            if (it) SyncFolder(a) else throw java.io.IOException("offline")
        })
        val audit = offline.inspect()
        assertFalse(audit.empty)
        assertEquals("offline",audit.bins.last().error)
        assertTrue(bin().inspect().empty)
        assertFalse(File(a,".isles-trash").exists())
        assertFalse(File(b,".isles-trash").exists())
    }

    @Test fun malformedNamesAndInProgressReceiptsAreNeverSuggested() {
        val root = File(b,".isles-trash").apply { mkdir() }
        val id = UUID.randomUUID().toString()
        val dir = SyncBook(db).trashIndex.apply { mkdirs() }
        File(dir,"$id.new").writeText("interrupted receipt")
        for (name in listOf("$id-photo.jpg","${UUID.randomUUID()}-.hidden","not-an-id.jpg",".isles-manual.part")) {
            File(root,name).writeText("keep")
        }
        val audit = bin().inspect()
        assertFalse(audit.empty)
        assertTrue(audit.pending.isEmpty())
        assertEquals(4, audit.bins.last().protectedCount)
        assertEquals(16L,audit.bins.last().bytes)
        assertEquals(0,bin().purge().count)
        assertEquals(4,root.listFiles()!!.size)
    }

    @Test fun incompleteDavListingDoesNotConfirmEmptyOrDiscardReceipt() {
        val existing = put("dav.jpg",false,TrashKind.DELETED)
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                val side = SyncFolder(v.root,v)
                val trash = SyncTrash(SyncBook(db),TrashPolicy(),{ if(it) SyncFolder(a) else side })
                for (code in listOf(200,403)) {
                    http.enqueue(MockResponse().setResponseCode(207).setBody("""<D:multistatus xmlns:D="DAV:"/>"""))
                    http.enqueue(MockResponse().setResponseCode(code))
                    val report = trash.inspect()
                    assertFalse(report.empty)
                    assertNotNull(report.bins.last().error)
                    assertEquals(listOf(existing),trash.items())
                }
            }
        }
    }

    @Test fun smbUntrackedCopyReviewSurvivesNewSessions() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        fun <T> connect(action: (SyncTrash, SyncFolder) -> T): T =
            SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
                val root = v.child(v.root,"orphan-review")
                if (v.list(v.root).none { it.file == root }) v.mkdir(root)
                val side = SyncFolder(root,v)
                action(SyncTrash(SyncBook(db),TrashPolicy(),{ if (it) SyncFolder(a) else side }),side)
            }
        val first = connect { trash,side ->
            val remote = requireNotNull(side.volume)
            assertTrue(trash.inspect().empty)
            val folder = File(side.base,".isles-trash")
            remote.mkdir(folder)
            val input = File(a,"photo").apply { writeText("photo") }
            for (name in listOf("A.jpg","B.jpg")) remote.upload(input,File(folder,"${UUID.randomUUID()}-$name")) {}
            trash.inspect().pending
        }
        assertEquals(2,first.size)
        connect { trash,_ -> assertEquals("A.jpg",trash.restoreUntracked(first.single { it.name=="A.jpg" })) }
        connect { trash,side ->
            assertEquals(1,trash.purgeUntracked(first.filter { it.name=="B.jpg" }).count)
            assertTrue(trash.inspect().empty)
            assertEquals(5L,side.stat(File(side.base,"A.jpg"))?.size)
        }
    }

    @Test fun davReviewChecksActualDirectoryBeforeAndAfterExplicitCleanup() {
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { v ->
                val side = SyncFolder(v.root,v)
                val trash = SyncTrash(SyncBook(db),TrashPolicy(),{ if(it) SyncFolder(a) else side })
                val name = "${UUID.randomUUID()}-photo.jpg"
                fun list(content: String) = http.enqueue(MockResponse().setResponseCode(207)
                    .setBody("""<D:multistatus xmlns:D="DAV:">$content</D:multistatus>"""))
                fun directory(hasCopy: Boolean) {
                    list("""<D:response><D:href>/.isles-trash/</D:href><D:collection/></D:response>""")
                    list(if (hasCopy) """<D:response><D:href>/.isles-trash/$name</D:href><D:getcontentlength>8</D:getcontentlength></D:response>""" else "")
                }
                directory(true)
                http.enqueue(MockResponse().setBody("12345678"))
                val pending = trash.inspect().pending
                assertEquals("photo.jpg",pending.single().name)
                directory(true)
                http.enqueue(MockResponse().setBody("12345678"))
                http.enqueue(MockResponse().setHeader("Content-Length",8))
                http.enqueue(MockResponse().setResponseCode(204))
                assertEquals(1,trash.purgeUntracked(pending).count)
                directory(false)
                assertTrue(trash.inspect().empty)
                val del = List(10) { http.takeRequest() }.single { it.method=="DELETE" }
                assertEquals("/.isles-trash/$name",del.path)
            }
        }
    }

    @Test fun newlyAddedChildPreventsPermanentRemoval() {
        val dir = File(a,"folder").apply { mkdir() }
        val original = SyncFolder(a).list(a).single()
        val late = File(dir,"late.txt").apply { writeText("keep") }
        assertThrows(IllegalArgumentException::class.java) { bin().permanent(true,original,setOf(original)) }
        assertEquals("keep",late.readText())
    }

    @Test fun neverPurgesInterruptedUpdateOrChangedCopy() {
        val original = File(a,"working").apply { writeText("abc") }
        val trash = bin()
        val staged = trash.stage(true,SyncFolder(a).list(a).single(),original.name,TrashKind.VERSION)
        val modified = put("other",false,TrashKind.DELETED)
        val stored = File(b,".isles-trash/${modified.storedName}").apply { appendText("edit") }
        now += 20*day
        val result = trash.purge(trash.items())
        assertEquals(0,result.count)
        assertTrue(result.failures.isNotEmpty())
        assertEquals("1234edit",stored.readText())
        trash.rollback(staged,original)
        assertEquals("abc",original.readText())
    }

    @Test fun legacyRequiresImportAndPreservesOriginalPath() {
        val dir = File(a,"sub").apply { mkdir() }
        val old = File(dir,".isles-old-${UUID.randomUUID()}-photo.jpg").apply { writeText("old") }
        val other = File(dir,".isles-deleted-manual").apply { writeText("keep") }
        pass()
        assertTrue(old.exists())
        val found = bin().legacy()
        assertEquals("sub/photo.jpg",found.single().path)
        bin().importLegacy(found)
        assertFalse(old.exists())
        assertTrue(other.exists())
        val receipt = bin().items().single()
        assertEquals(now,receipt.saved)
        assertEquals("sub/photo.jpg",bin().restore(receipt))
        assertEquals("old",File(dir,"photo.jpg").readText())
    }

    @Test fun smbRestoreAndPurgeAfterReconnect() {
        org.junit.Assume.assumeTrue(System.getenv("ISLES_SMB_TEST") == "true")
        val baseName = "trash-test"
        fun remote(block: (SyncFolder, SyncTrash) -> Unit) {
            SmbVolume("127.0.0.1:15445/sample","tester","sample-only").use { v ->
                val base = File(v.root,baseName)
                if (v.list(v.root).none { it.file == base }) v.mkdir(base)
                val side = SyncFolder(base,v)
                block(side,SyncTrash(SyncBook(db),TrashPolicy(),{ if (it) SyncFolder(a) else side }))
            }
        }
        val src = File(a,"文档.txt").apply { writeText("from phone") }
        remote { side,_ -> SyncEngine(SyncFolder(a),side,Direction.BOTH,SyncBook(db)).run() }
        assertTrue(src.delete())
        remote { side,_ -> assertEquals(1,SyncEngine(SyncFolder(a),side,Direction.BOTH,SyncBook(db)).run().archived) }
        remote { side,trash ->
            assertEquals("文档.txt",trash.restore(trash.items().single()))
            assertEquals(10L,side.stat(File(side.base,"文档.txt"))!!.size)
            val item = side.list(side.base).single { it.name == src.name }
            trash.commit(trash.stage(false,item,item.name,TrashKind.DELETED))
        }
        remote { _,trash ->
            assertEquals(1,trash.purge(trash.items()).count)
            assertTrue(trash.items().isEmpty())
        }
    }

    @Test fun webDavCleanupUsesExactRecordedDestinationOnly() {
        MockWebServer().use { http ->
            DavVolume(http.url("/").toString(),"","").use { volume ->
                val side = SyncFolder(volume.root,volume)
                val trash = SyncTrash(SyncBook(db),TrashPolicy(),{ side })
                fun listing(contents: String) = http.enqueue(MockResponse().setResponseCode(207)
                    .setBody("""<D:multistatus xmlns:D="DAV:">$contents</D:multistatus>"""))
                http.enqueue(MockResponse().setBody("copy"))
                listing("")
                http.enqueue(MockResponse().setResponseCode(201))
                http.enqueue(MockResponse().setResponseCode(201))
                val entry = Entry(File(side.base,"doc"),false,4,0)
                trash.commit(trash.stage(false,entry,"doc",TrashKind.DELETED))
                val stored = trash.items().single().storedName
                listing("""<D:response><D:href>/.isles-trash/$stored</D:href><D:getcontentlength>4</D:getcontentlength></D:response>""")
                http.enqueue(MockResponse().setBody("copy"))
                http.enqueue(MockResponse().setHeader("Content-Length",4))
                http.enqueue(MockResponse().setResponseCode(204))
                assertEquals(1,trash.purge(trash.items()).count)
                val req = List(8) { http.takeRequest() }.last()
                assertEquals("DELETE",req.method)
                assertEquals("/.isles-trash/$stored",req.path)
            }
        }
    }
}
