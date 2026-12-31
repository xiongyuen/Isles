package io.isles.files

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.concurrent.CancellationException

const val GIB = 1024L * 1024 * 1024
private const val DAY = 86_400_000L
private const val BIN = ".isles-trash"

data class TrashPolicy(
    val enabled: Boolean = true, val deletedDays: Int = 7, val versionDays: Int = 7,
    val limit: Long = 5 * GIB
) {
    init { require(deletedDays > 0 && versionDays > 0 && limit > 0) }
}

enum class TrashKind(val title: String) { DELETED("同步删除"), VERSION("历史版本") }

data class TrashItem(
    val id: String, val path: String, val phone: Boolean, val kind: TrashKind,
    val saved: Long, val size: Long, val folder: Boolean, val modified: Long,
    val signature: String, val committed: Boolean
) {
    val name get() = path.substringAfterLast('/')
    val storedName get() = "$id-" + if (name.toByteArray().size <= 212) name else name.takeLast(64)
    val side get() = if (phone) "手机" else "服务器"
    init {
        require(UUID.fromString(id).toString() == id && size >= 0 && saved > 0)
        path.split('/').forEach { require(!validSegment(it).startsWith('.')) }
    }
    fun expired(policy: TrashPolicy, now: Long): Boolean {
        val days = if (kind == TrashKind.DELETED) policy.deletedDays else policy.versionDays
        return now - saved >= days * DAY
    }
}

// Ordinary and scheduled purges require a private receipt. Untracked copies
// never enter the automatic purge queue, even after a successful scan.
class TrashIndex(book: SyncBook) {
    private val dir = book.trashIndex
    private fun files(): List<File> {
        if (Files.notExists(dir.toPath())) return emptyList()
        return dir.listFiles()?.toList() ?: throw IOException("无法读取回收站记录")
    }
    internal fun reservedIds() = files().filter { it.extension == "properties" || it.extension == "new" }
        .mapTo(mutableSetOf()) { it.nameWithoutExtension.lowercase() }
    private fun file(id: String) = File(dir, "$id.properties")
    fun save(item: TrashItem) {
        require(dir.isDirectory || dir.mkdirs()) { "无法创建回收站记录" }
        val fields = Properties().apply {
            setProperty("path", item.path)
            setProperty("phone", item.phone.toString())
            setProperty("kind", item.kind.name)
            setProperty("saved", item.saved.toString())
            setProperty("size", item.size.toString())
            setProperty("folder", item.folder.toString())
            setProperty("modified", item.modified.toString())
            setProperty("signature", item.signature)
            setProperty("committed", item.committed.toString())
        }
        val next = File(dir, item.id + ".new")
        FileOutputStream(next).use { fields.store(it, null); it.fd.sync() }
        Files.move(next.toPath(), file(item.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
    fun remove(item: TrashItem) { Files.deleteIfExists(file(item.id).toPath()) }
    fun items(): List<TrashItem> = files().filter { it.extension == "properties" }.map { f ->
        val p = Properties()
        f.inputStream().use { p.load(it) }
        fun field(name: String) = requireNotNull(p.getProperty(name))
        TrashItem(f.nameWithoutExtension, field("path"), field("phone").toBooleanStrict(),
            TrashKind.valueOf(field("kind")), field("saved").toLong(), field("size").toLong(),
            field("folder").toBooleanStrict(), field("modified").toLong(), field("signature"),
            field("committed").toBooleanStrict())
    }.sortedByDescending { it.saved }
}

data class LegacyCopy(val phone: Boolean, val item: Entry, val path: String, val kind: TrashKind)
data class PurgeResult(val count: Int, val bytes: Long, val failures: List<String>)

// Do not retain a File from a previous SMB/WebDAV session. Its root is ephemeral.
data class UntrackedCopy(val phone: Boolean, val storedName: String, val folder: Boolean,
                         val modified: Long, val size: Long, val signature: String) {
    val name get() = storedName.drop(37)
    val side get() = if (phone) "手机" else "服务器"
}
data class BinCheck(val phone: Boolean, val count: Int = 0, val bytes: Long = 0,
                    val protectedCount: Int = 0, val pending: List<UntrackedCopy> = emptyList(),
                    val error: String? = null)
data class TrashCheck(val bins: List<BinCheck>, val removed: Int) {
    val pending = bins.flatMap { it.pending }
    val empty = bins.size == 2 && bins.all { it.error == null && it.count == 0 }
}

private val generatedName = Regex("""[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}-(?!\.).+""")

class SyncTrash(
    private val book: SyncBook, val policy: TrashPolicy, private val folder: (Boolean) -> SyncFolder,
    private val check: () -> Unit = {}, private val now: () -> Long = System::currentTimeMillis,
    private val otherClaims: () -> Set<String> = { emptySet() }
) {
    private val index = TrashIndex(book)
    private val ready = mutableSetOf<Boolean>()
    fun items() = index.items()

    // Only exact, retired UUIDs issued by this task. Never glob hidden files or
    // promote an unverified .part discovered during a directory scan.
    data class Retired(val id: String, val origin: String, val stamp: Stamp, val hash: String)

    private fun retiredFile(id: String, origin: String): Pair<SyncFolder, File>? {
        require(UUID.fromString(id).toString() == id && origin.first() in "PS")
        val path = origin.drop(1)
        val state = book.load(path)
        if (state["part"] == id || state["swap"] != null) return null
        val side = folder(origin.first() == 'P')
        val parts = path.split('/').map { validSegment(it) }
        val parent = parts.dropLast(1).fold(side.base) { dir, name ->
            val child = side.list(dir).singleOrNull { it.name == name } ?: return null
            require(child.folder && !child.reparse)
            child.file
        }
        val file = side.list(parent).singleOrNull { it.name == ".isles-$id.part" } ?: return null
        require(!file.folder && !file.reparse && file.file == File(parent, file.name))
        return side to file.file
    }

    fun retired(): List<Retired> {
        val records = book.load("/retired")
        return records.stringPropertyNames().mapNotNull { id ->
            check()
            val origin = records.getProperty(id)
            val (side, file) = retiredFile(id, origin) ?: return@mapNotNull null
            val stamp = side.stat(file) ?: return@mapNotNull null
            Retired(id, origin, stamp, side.digest(file, stamp.size, check))
        }
    }

    fun purgeRetired(selected: List<Retired>): PurgeResult {
        val records = book.load("/retired")
        var count = 0
        var freed = 0L
        val errors = mutableListOf<String>()
        for (copy in selected) {
            check()
            if (records[copy.id] != copy.origin) continue
            val (side, file) = retiredFile(copy.id, copy.origin) ?: continue
            val stamp = copy.stamp
            if (side.stat(file) != stamp || side.digest(file, stamp.size, check) != copy.hash) {
                errors.add("断点已变化，已保留")
                continue
            }
            side.eraseOne(Entry(file, false, stamp.size, stamp.modified))
            records.remove(copy.id)
            book.save("/retired", records)
            count++
            freed += stamp.size
        }
        return PurgeResult(count, freed, errors)
    }

    private fun bin(phone: Boolean, create: Boolean): File {
        val side = folder(phone)
        val root = File(side.base, BIN)
        if (phone !in ready) {
            val entry = side.list(side.base).firstOrNull { it.name.equals(BIN, true) }
            if (entry == null) {
                if (!create) throw IOException("找不到回收站目录，请检查连接")
                side.mkdir(root)
            } else require(entry.folder && !entry.reparse && entry.file == root) { "回收站目录不可用" }
            ready.add(phone)
        }
        return root
    }

    private data class Tree(val entries: List<Entry>, val bytes: Long, val signature: String)
    private fun tree(side: SyncFolder, root: Entry, strong: Boolean = true,
                     expected: Map<File,String>? = null): Tree {
        val entries = mutableListOf<Entry>()
        var size = 0L
        val digest = MessageDigest.getInstance("SHA-256")
        fun visit(item: Entry, depth: Int) {
            check()
            require(depth < 100 && !item.reparse) { "回收站内容含有链接或目录过深" }
            if (side.volume == null) require(item.file.canonicalFile == item.file &&
                !Files.isSymbolicLink(item.file.toPath())) { "不允许操作链接" }
            entries.add(item)
            val path = item.file.relativeTo(root.file).invariantSeparatorsPath
            if (item.folder) {
                digest.update("D$path\n".toByteArray())
                for (child in side.list(item.file, requireSelf = true).sortedBy { it.name }) {
                    require(child.file.parentFile == item.file)
                    validSegment(child.name)
                    visit(child, depth + 1)
                }
            } else {
                require(item.size >= 0) { "无法核对文件大小" }
                size = Math.addExact(size, item.size)
                if (strong) {
                    val content = side.digest(item.file, item.size, check)
                    require(expected == null || expected[item.file] == content) { "文件内容已变化，已停止" }
                    digest.update(content.toByteArray())
                }
                digest.update("F${item.size}:${item.modified}:$path\n".toByteArray())
            }
        }
        visit(root, 0)
        return Tree(entries, size, (if (strong) "v2:" else "") + digest.finishHash())
    }

    private fun erase(side: SyncFolder, tree: Tree) {
        for (entry in tree.entries.asReversed()) {
            check()
            side.eraseOne(entry)
        }
    }

    fun permanent(phone: Boolean, item: Entry, verified: Set<Entry>, expected: Map<File,String>? = null) {
        val side = folder(phone)
        val snapshot = tree(side, item, expected = expected)
        require(snapshot.entries.toSet() == verified) { "删除前目录内容已变化，已停止" }
        erase(side, snapshot)
    }

    // Keep a protected receipt until the replacement file has been published.
    fun stage(phone: Boolean, item: Entry, path: String, kind: TrashKind, verified: Set<Entry>? = null,
              id: String = UUID.randomUUID().toString(), expected: Map<File,String>? = null): TrashItem {
        val side = folder(phone)
        val snapshot = tree(side, item, expected = expected)
        require(verified == null || snapshot.entries.toSet() == verified) { "移入回收站前目录内容已变化，已停止" }
        val receipt = TrashItem(id, path, phone, kind, now(), snapshot.bytes,
            item.folder, item.modified, snapshot.signature, false)
        val target = File(bin(phone, true), receipt.storedName)
        check()
        index.save(receipt)
        try {
            side.archive(item, target)
        } catch (e: Exception) {
            // A network timeout may arrive after MOVE. Keep uncertain entries recoverable.
            runCatching { if (side.absent(target, item.folder)) index.remove(receipt) }
            throw e
        }
        return receipt
    }

    fun commit(item: TrashItem) = index.save(item.copy(committed = true))

    fun rollback(item: TrashItem, target: File) {
        val side = folder(item.phone)
        val stored = File(bin(item.phone, false), item.storedName)
        require(side.absent(target, item.folder))
        side.archive(Entry(stored, item.folder, if (item.folder) 0 else item.size, item.modified), target)
        index.remove(item)
    }

    fun restore(item: TrashItem): String {
        require(item in index.items()) { "回收站记录已变化，请刷新" }
        val side = folder(item.phone)
        val source = side.list(bin(item.phone, false)).singleOrNull { it.name == item.storedName }
            ?: throw IOException("副本不存在，请检查原目录")
        require(!source.reparse && source.folder == item.folder)
        var parent = side.base
        for (part in item.path.split('/').dropLast(1)) {
            check()
            val sub = side.list(parent).firstOrNull { it.name.equals(part, true) }
            if (sub == null) {
                parent = File(parent, part)
                side.mkdir(parent)
            } else {
                require(sub.folder && !sub.reparse && sub.name == part) { "原路径不可用" }
                parent = sub.file
            }
        }
        val target = restoreTo(side, source, parent, item.name)
        index.remove(item)
        return target
    }

    private fun restoreTo(side: SyncFolder, source: Entry, parent: File, original: String): String {
        val taken = side.list(parent).map { it.name.lowercase() }.toSet()
        var name = original
        var n = 1
        while (name.lowercase() in taken) name = "恢复-${n++}-" + original.takeLast(72)
        val target = File(parent, name)
        check()
        side.archive(source, target)
        return target.relativeTo(side.base).invariantSeparatorsPath
    }

    // A missing listing is not proof of deletion. Check the exact path before
    // retiring any receipt, and never create a directory just to inspect it.
    private fun contents(side: SyncFolder): Map<String,Entry>? {
        val root = File(side.base, BIN)
        val bins = side.list(side.base).filter { it.name.equals(BIN, true) }
        if (bins.isEmpty()) {
            require(side.absent(root, true)) { "回收站目录未列出，无法确认状态" }
            return null
        }
        val bin = bins.single()
        require(bin.folder && !bin.reparse && bin.file == root) { "回收站目录不可用" }
        val entries = linkedMapOf<String, Entry>()
        for (entry in side.list(root)) {
            require(entry.file.parentFile == root && entry.file.normalize() == entry.file)
            require(entries.put(validSegment(entry.name), entry) == null) { "回收站有重复条目，请刷新" }
        }
        return entries
    }

    private fun candidate(entry: Entry, claimed: Set<String>): Boolean =
        !entry.reparse && generatedName.matches(entry.name) && entry.name.take(36) !in claimed &&
            entry.name.drop(37).isNotBlank()

    private fun snapshot(phone: Boolean, entry: Entry, tree: Tree) = UntrackedCopy(
        phone, entry.name, entry.folder, entry.modified, tree.bytes, tree.signature)

    fun inspect(): TrashCheck {
        val records = items()
        val claimed = index.reservedIds() + otherClaims()
        var removed = 0
        val bins = listOf(true, false).map { phone ->
            try {
                check()
                val side = folder(phone)
                val listing = contents(side)
                val byName = listing.orEmpty()
                val own = records.filter { it.phone == phone }.associateBy { it.storedName }
                for ((name, record) in own) {
                    check()
                    if (name !in byName) {
                        require(listing == null || side.absent(File(File(side.base, BIN), name), record.folder)) {
                            "目录列表不完整，已保留原记录"
                        }
                        index.remove(record)
                        removed++
                    }
                }
                val pending = mutableListOf<UntrackedCopy>()
                var protectedCount = 0
                var total = 0L
                var incomplete = false
                for (entry in byName.values) {
                    check()
                    try {
                        val tree = tree(side, entry, strong = entry.name !in own && candidate(entry, claimed))
                        total = Math.addExact(total, tree.bytes)
                        if (entry.name in own) continue
                        if (candidate(entry, claimed) && tree.entries.none { it.name.equals(BIN, true) }) {
                            pending.add(snapshot(phone, entry, tree))
                        } else protectedCount++
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { incomplete = true; protectedCount++ }
                }
                BinCheck(phone, byName.size, total, protectedCount, pending,
                    if (incomplete) "部分内容无法核对，已保护" else null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { BinCheck(phone, error = e.message ?: "无法连接") }
        }
        return TrashCheck(bins, removed)
    }

    // Re-list and re-check claims and metadata after confirmation, within the
    // same serial lock as sync, including when the network session changed.
    private fun verified(side: SyncFolder, entries: Map<String,Entry>, copy: UntrackedCopy, claimed: Set<String>): Tree {
        val item = entries[copy.storedName]
        require(item != null && candidate(item, claimed)) { "副本已移动或已有任务记录，请刷新" }
        val tree = tree(side, item)
        require(tree.entries.none { it.name.equals(BIN, true) } && snapshot(copy.phone, item, tree) == copy) {
            "副本已变化，请重新核对"
        }
        return tree
    }

    fun restoreUntracked(copy: UntrackedCopy): String {
        val side = folder(copy.phone)
        val tree = verified(side, contents(side).orEmpty(), copy, index.reservedIds() + otherClaims())
        return restoreTo(side, tree.entries.first(), side.base, validSegment(copy.name))
    }

    fun purgeUntracked(selected: List<UntrackedCopy>): PurgeResult {
        val claimed = index.reservedIds() + otherClaims()
        var count = 0
        var freed = 0L
        val failures = mutableListOf<String>()
        for ((phone, copies) in selected.distinct().groupBy { it.phone }) {
            try {
                val side = folder(phone)
                val entries = contents(side).orEmpty()
                for (copy in copies) {
                    check()
                    val tree = verified(side, entries, copy, claimed)
                    erase(side, tree)
                    count++
                    freed += tree.bytes
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures.add(e.message ?: "清理失败") }
        }
        return PurgeResult(count, freed, failures)
    }

    fun candidates(): List<TrashItem> {
        val all = items()
        var total = all.sumOf { it.size }
        val time = now()
        val eligible = all.asReversed().filter { it.committed }
        val expired = eligible.filter { it.expired(policy, time) }
        total -= expired.sumOf { it.size }
        val result = expired.toMutableList()
        for (item in eligible) {
            if (total <= policy.limit) break
            if (!item.expired(policy, time)) {
                result.add(item)
                total -= item.size
            }
        }
        return result
    }

    fun purge(selected: List<TrashItem> = candidates()): PurgeResult {
        val requested = selected.filter { it.committed }.associateBy { it.id }
        var count = 0
        var freed = 0L
        val failures = mutableListOf<String>()
        if (requested.isEmpty()) return PurgeResult(0, 0, failures)
        val current = items().filter { requested[it.id] == it }
        for ((phone, records) in current.groupBy { it.phone }) {
            try {
                val side = folder(phone)
                val root = bin(phone, false)
                val entries = side.list(root).associateBy { it.name }
                for (record in records.sortedBy { it.saved }) {
                    check()
                    val item = entries[record.storedName]
                    if (item == null) {
                        if (side.absent(File(root, record.storedName), record.folder)) index.remove(record)
                        continue
                    }
                    if (!record.signature.startsWith("v2:")) {
                        failures.add("旧版副本缺少内容校验，已保留，可恢复后自行处理")
                        continue
                    }
                    val snapshot = tree(side, item)
                    if (record.signature != snapshot.signature || record.size != snapshot.bytes) {
                        failures.add("内容已变化，保留 ${record.path}")
                        continue
                    }
                    erase(side, snapshot)
                    index.remove(record)
                    count++
                    freed += snapshot.bytes
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failures.add(e.message ?: "清理失败") }
        }
        return PurgeResult(count, freed, failures)
    }

    fun legacy(): List<LegacyCopy> {
        val result = mutableListOf<LegacyCopy>()
        val pattern = Regex("""\.isles-(old|deleted)-([0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12})-(.+)""")
        for (phone in listOf(true, false)) {
            val side = folder(phone)
            fun scan(dir: File, depth: Int) {
                require(depth < 96)
                check()
                for (entry in side.list(dir)) {
                    if (entry.reparse || entry.file.parentFile != dir) continue
                    val match = pattern.matchEntire(entry.name)
                    if (match != null) {
                        val original = validSegment(match.groupValues[3])
                        if (!original.startsWith('.')) {
                            val path = File(dir, original).relativeTo(side.base).invariantSeparatorsPath
                            result.add(LegacyCopy(phone, entry, path,
                                if (match.groupValues[1] == "old") TrashKind.VERSION else TrashKind.DELETED))
                        }
                    } else if (entry.folder && !entry.name.startsWith('.')) scan(entry.file, depth + 1)
                }
            }
            scan(side.base, 0)
        }
        return result
    }

    fun importLegacy(copies: List<LegacyCopy>) {
        for (copy in copies) {
            check()
            val side = folder(copy.phone)
            val original = File(side.base, copy.path)
            val file = File(original.parentFile, copy.item.name)
            val actual = side.list(file.parentFile!!).single { it.file == file }
            require(actual.copy(file = copy.item.file) == copy.item) { "旧副本已变化，请重新扫描" }
            commit(stage(copy.phone, actual, copy.path, copy.kind))
        }
    }
}
