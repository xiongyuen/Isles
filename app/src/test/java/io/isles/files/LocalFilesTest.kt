package io.isles.files

import java.io.File
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalFilesTest {
    @Test fun deepSearchWithSameNamesAndHiddenSubtrees() = kotlinx.coroutines.runBlocking {
        val grandchild = fs.create(src, "第三层", true)
        val f = fs.create(grandchild, "trip.JPG", false)
        val g = fs.create(dst, "trip.JPG", false)
        val secret = fs.create(dst, ".hidden", true)
        fs.create(secret, "other.jpg", false)
        var final: SearchStatus? = null
        val hits = searchTree(root, "jPg", false, fs::list, {}) { status, _ -> final = status }
        assertEquals(setOf(f, g), hits.map { it.file }.toSet())
        assertEquals(4, final?.folders)
        assertEquals(3, searchTree(root, "jpg", true, fs::list, {}) { _, _ -> }.size)
        assertEquals(setOf(src, g), topLevelSelection(setOf(src, grandchild, f, g)).toSet())
    }

    @Test fun searchSkipsUnreadableAndSupportsCancellation() = kotlinx.coroutines.runBlocking {
        fs.create(dst, "wanted.jpg", false)
        val blocked = src
        var skipped = 0
        val hits = searchTree(root, "wanted", true, {
            if (it == blocked) throw IOException("restricted")
            fs.list(it)
        }, {}) { status, _ -> skipped = status.skipped }
        assertEquals(1, hits.size)
        assertEquals(1, skipped)
        var checks = 0
        try {
            searchTree(root, "wanted", true, fs::list, { if (++checks > 1) throw CancellationException() }) { _, _ -> }
            fail("expected cancellation")
        } catch (_: CancellationException) { assertEquals(2, checks) }
    }
    @get:Rule val sandbox = TemporaryFolder()
    private val fs by lazy { LocalFiles(sandbox.newFolder("shared")) }
    private val root get() = fs.root
    private val src by lazy { fs.create(root, "照片", true) }
    private val dst by lazy { fs.create(root, "Download", true) }

    @Test fun recentFilesAcrossDirectoriesUseOriginalPaths() {
        val a = fs.create(src, "照片.jpg", false).apply { writeText("a") }
        val b = fs.create(dst, "照片.jpg", false).apply { writeText("b") }
        val recent = listOf(fs.list(src).single(), fs.list(dst).single())
        val out = fs.create(root, "out", true)
        val copy = fs.transfer(fs.verifyRecent(recent.first()), out, false)
        assertEquals("a", copy.readText())
        assertThrows(IOException::class.java) { fs.transfer(fs.verifyRecent(recent.last()), out, true) }
        assertTrue(b.isFile)
        val moved = fs.transfer(fs.verifyRecent(recent.last()), root, true)
        assertEquals("b", moved.readText())
        assertFalse(b.exists())
        fs.deleteRecent(recent.first())
        assertFalse(a.exists())
        assertEquals("a", copy.readText())
        assertEquals("b", moved.readText())
    }

    @Test fun recentDeleteRefusesChangedFilesDirectoriesAndOutsidePaths() {
        val file = fs.create(src, "file", false).apply { writeText("old") }
        val before = fs.list(src).single()
        file.writeText("updated")
        assertThrows(IllegalArgumentException::class.java) { fs.deleteRecent(before) }
        assertEquals("updated", file.readText())
        fs.delete(file)
        val folder = fs.create(src, "file", true)
        val keep = fs.create(folder, "keep", false)
        assertThrows(IllegalArgumentException::class.java) { fs.deleteRecent(before) }
        assertTrue(keep.exists())
        val outside = sandbox.newFile("outside")
        assertThrows(IllegalArgumentException::class.java) {
            fs.deleteRecent(Entry(outside, false, outside.length(), outside.lastModified()))
        }
        assertTrue(outside.exists())
    }

    @Test fun bothDirectionsForEverySortKeepFoldersFirst() {
        val entries = listOf(
            Entry(File("A.zip"), false, 20, 10), Entry(File("B.txt"), false, 10, 20),
            Entry(File("A"), true, 0, 20), Entry(File("B"), true, 0, 10)
        )
        for (order in Order.entries) {
            val asc = arrange(entries, order, false, false, "")
            val desc = arrange(entries, order, true, false, "")
            assertEquals(listOf(true, true, false, false), desc.map { it.folder })
            assertEquals(asc.take(2).reversed() + asc.takeLast(2).reversed(), desc)
            assertEquals(if (order == Order.SIZE || order == Order.TYPE) "B.txt" else "A.zip", asc[2].name)
        }
    }

    @Test fun recursiveCopyPreservesOriginalAndHiddenFiles() {
        val nested = fs.create(src, "空 目录", true)
        fs.create(src, ".hidden", false).writeText("样本")
        val copied = fs.transfer(src, dst, false)
        assertTrue(File(copied, nested.name).isDirectory)
        assertEquals("样本", File(copied, ".hidden").readText())
        fs.delete(copied)
        assertFalse(copied.exists())
        assertEquals("样本", File(src, ".hidden").readText())
    }

    @Test fun moveAndRename() {
        val f = fs.create(src, "a", false).apply { writeText("data") }
        val moved = fs.transfer(f, dst, true)
        assertFalse(f.exists())
        val renamed = fs.transfer(moved, dst, true, "b.txt")
        assertFalse(moved.exists())
        assertEquals("data", renamed.readText())
    }

    @Test fun conflictsNeverOverwrite() {
        val file = fs.create(src, "a", false).apply { writeText("original") }
        val other = fs.create(dst, "a", false).apply { writeText("existing") }
        for (move in listOf(true, false))
            assertThrows(IOException::class.java) { fs.transfer(file, dst, move) }
        assertEquals("existing", other.readText())
        assertEquals("original", file.readText())
    }

    @Test fun cannotNestInsideSource() {
        val nested = fs.create(src, "nested", true)
        for (move in listOf(true, false))
            assertThrows(IllegalArgumentException::class.java) { fs.transfer(src, nested, move) }
        assertTrue(nested.listFiles()!!.isEmpty())
    }

    @Test fun pathBoundaries() {
        val outside = sandbox.newFile("private")
        assertThrows(IllegalArgumentException::class.java) { fs.delete(root) }
        assertThrows(IllegalArgumentException::class.java) { fs.delete(outside) }
        assertTrue(outside.exists())
        listOf(".", "..", "../a", "a/b", " ", "bad?", "a".repeat(256)).forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { fs.create(root, bad, false) }
        }
    }

    @Test fun cancellationCleansPartialFilesOnly() {
        val bytes = ByteArray(500000) { it.toByte() }
        val original = fs.create(src, "big", false).apply { writeBytes(bytes) }
        val existing = fs.create(dst, "keep", false)
        var ticks = 0
        assertThrows(CancellationException::class.java) {
            fs.transfer(src, dst, false) { if (++ticks == 5) throw CancellationException() }
        }
        assertArrayEquals(bytes, original.readBytes())
        assertEquals(listOf(existing), dst.listFiles()!!.toList())
    }

    @Test fun sortSearchAndVisibility() {
        fs.create(root, "A.PNG", false)
        fs.create(root, "B.png", false).writeText("data")
        fs.create(root, ".hidden", false)
        val folder = src
        val entries = fs.list(root)
        assertEquals(listOf(folder.name, "B.png", "A.PNG"),
            arrange(entries, Order.SIZE, true, false, "").map { it.name })
        assertEquals(2, arrange(entries, Order.NAME, false, true, "png").size)
        assertEquals(4, arrange(entries, Order.NAME, false, true, "").size)
    }
}
