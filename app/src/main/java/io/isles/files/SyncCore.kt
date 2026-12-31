package io.isles.files

import java.io.*
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.Properties

enum class Direction(val label: String) {
    ADD("仅新增备份"), UP("单向上传"), DOWN("单向下载"), BOTH("双向同步")
}
enum class Timing(val label: String) { MANUAL("手动"), PERIODIC("定时"), LIVE("实时") }
data class Stamp(val size: Long, val modified: Long) {
    override fun toString() = "$size:$modified"
}
private fun Entry.stamp() = Stamp(size, modified)
interface SyncSink : Closeable {
    fun write(pos: Long, bytes: ByteArray, count: Int)
    fun flush()
}

class SyncFolder(val base: File, val volume: NetworkVolume? = null) {
    private val local = if (volume == null) LocalFiles(base) else null
    init {
        if (local != null) require(base == local.root && base.isDirectory) { "手机目录不存在或已变化" }
        else require(volume!!.owns(base) && !(volume is SmbVolume && volume.serverRoot(base))) { "请先进入共享文件夹" }
    }

    fun list(dir: File, requireSelf: Boolean = false) =
        if (volume is DavVolume) volume.checkedList(dir, requireSelf) else volume?.list(dir) ?: local!!.list(dir)
    fun absent(file: File, directory: Boolean): Boolean {
        // A partial listing or denied access must never count as a deletion.
        if (volume is DavVolume) return volume.syncAbsent(file, directory)
        if (volume != null) return volume.syncStat(file) == null
        local!!.verify(file)
        return try {
            Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            false
        } catch (_: NoSuchFileException) { true }
    }

    fun archive(item: Entry, target: File) {
        for (f in listOf(item.file, target)) {
            require(f != base && f.normalize() == f && f.toPath().startsWith(base.toPath()))
        }
        require(!item.reparse)
        when (volume) {
            is SmbVolume -> volume.move(item, target)
            is DavVolume -> volume.archive(item, target)
            else -> {
                if (!item.folder) local!!.verifyRecent(item)
                move(item.file, target)
            }
        }
    }

    internal fun eraseOne(item: Entry) {
        val file = item.file
        require(file != base && file.normalize() == file && file.toPath().startsWith(base.toPath()) && !item.reparse)
        when (volume) {
            is SmbVolume -> volume.deleteOne(item)
            is DavVolume -> volume.eraseOne(item)
            else -> {
                local!!.verify(file)
                if (item.folder) {
                    require(file.isDirectory)
                    Files.delete(file.toPath())
                } else local.deleteRecent(item)
            }
        }
    }
    fun mkdir(dir: File) {
        if (volume != null) volume.mkdir(dir)
        else local!!.create(requireNotNull(dir.parentFile), dir.name, true)
    }
    fun stat(file: File): Stamp? {
        if (volume != null) return volume.syncStat(file)
        local!!.verify(file)
        if (!file.exists()) return null
        require(file.isFile) { "目标不是文件" }
        return Stamp(file.length(), file.lastModified())
    }
    fun move(from: File, to: File) {
        if (volume != null) volume.syncMove(from, to)
        else {
            local!!.verify(from)
            local.verify(to)
            Files.move(from.toPath(), to.toPath())
        }
    }
    fun transferReader(file: File, length: Long, start: Long = 0): RemoteReader =
        if (volume is SmbVolume) volume.transferReader(file,length,start) else reader(file)

    fun reader(file: File): RemoteReader {
        if (volume != null) return volume.reader(file)
        local!!.verify(file)
        val f = RandomAccessFile(file, "r")
        return object : RemoteReader {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
                f.seek(pos)
                return f.read(dest, offset, count)
            }
            override fun close() = f.close()
        }
    }
    fun sink(file: File, offset: Long, existing: Boolean): SyncSink {
        if (volume != null) return volume.syncSink(file, offset, existing)
        local!!.verify(file)
        if (!existing) Files.createFile(file.toPath())
        val out = RandomAccessFile(file, "rw")
        if (out.length() != offset) { out.close(); throw IOException("本地断点已变化") }
        return object : SyncSink {
            override fun write(pos: Long, bytes: ByteArray, count: Int) {
                out.seek(pos)
                out.write(bytes, 0, count)
            }
            override fun flush() = out.fd.sync()
            override fun close() = out.close()
        }
    }
}

// Each task gets a private directory. Keys are relative to the selected folder, never a
// temporary SMB session ID. A crash leaves either the old checkpoint or the new one.
class SyncBook(private val dir: File) {
    internal val trashIndex get() = File(dir, "trash-v1")
    init { require(dir.isDirectory || dir.mkdirs()) { "无法建立同步记录" } }
    private fun file(path: String): File {
        val key = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        return File(dir, key)
    }
    fun load(path: String): Properties = Properties().apply {
        val file = file(path)
        if (file.isFile) file.inputStream().use { load(it) }
    }
    fun save(path: String, value: Properties) {
        val final = file(path)
        val next = File(dir, final.name + ".new")
        FileOutputStream(next).use { value.store(it, null); it.fd.sync() }
        Files.move(next.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
    fun retire(path: String, state: Properties) {
        val id = state.getProperty("part") ?: return
        val upload = state.getProperty("version")?.substringBefore(':')?.toBooleanStrictOrNull() ?: return
        val records = load("/retired")
        records.setProperty(id, (if (upload) "S" else "P") + path)
        save("/retired", records)
    }
    fun forget(path: String) { Files.deleteIfExists(file(path).toPath()) }

    // A task changing direction must observe a pair in its new mode before
    // missing entries can propagate. This also protects pre-upgrade backups.
    fun generation(policy: String): String {
        val state = load("/policy")
        if (state.getProperty("policy") != policy || state.getProperty("id") == null) {
            state.setProperty("policy", policy)
            state.setProperty("id", UUID.randomUUID().toString())
            save("/policy", state)
        }
        return state.getProperty("id")
    }
}

data class SyncResult(var copied: Int = 0, var skipped: Int = 0, var conflicts: Int = 0,
                      var resumed: Long = 0, var written: Long = 0, var whole: Int = 0,
                      var archived: Int = 0, var keptMissing: Int = 0,
                      var cleanup: PurgeResult? = null,
                      val archivedPaths: MutableList<String> = mutableListOf(),
                      val issues: MutableList<String> = mutableListOf())
data class Transfer(val path: String, val done: Long, val size: Long, val offset: Long, val note: String)

private fun RemoteReader.fill(pos: Long, bytes: ByteArray, count: Int, check: () -> Unit) {
    var read = 0
    while (read < count) {
        check()
        val n = readAt(pos + read, bytes, read, count - read)
        if (n <= 0) throw EOFException("文件长度变化或传输中断")
        read += n
    }
}

class SyncEngine(
    private val phone: SyncFolder, private val server: SyncFolder, private val direction: Direction,
    private val book: SyncBook, private val check: () -> Unit = {},
    propagateDeletes: Boolean = direction == Direction.BOTH,
    private val trashPolicy: TrashPolicy = TrashPolicy(),
    private val report: (Transfer) -> Unit = {}
) {
    private val trash = SyncTrash(book, trashPolicy, { if (it) phone else server }, check)
    val result = SyncResult()
    private val buffer = ByteArray(1024 * 1024)
    private val upload get() = direction != Direction.DOWN
    private val download get() = direction == Direction.DOWN || direction == Direction.BOTH
    private val deletes = propagateDeletes && direction != Direction.ADD
    private lateinit var generation: String

    private data class Removal(val path: String, val item: Entry, val onPhone: Boolean, val missing: File)
    private val pending = mutableListOf<Removal>()

    fun run(): SyncResult {
        check()
        generation = book.generation("$direction/$deletes")
        visit(phone.base, server.base, "", 0, true, true) {}
        // Do not act on an absence until both scans have completed without errors.
        for (removal in pending) archive(removal)
        result.cleanup = trash.purge()
        return result
    }

    private fun visible(name: String) = !name.startsWith('.') && !name.endsWith(".part", true) &&
        !name.endsWith(".tmp", true) && !name.endsWith(".crdownload", true)

    private fun entries(folder: SyncFolder, dir: File): Map<String, Entry> {
        check()
        return folder.list(dir).filter { visible(it.name) }.associateBy { validSegment(it.name) }
    }

    private fun conflict(path: String) {
        result.conflicts++
        if (result.issues.size < 6) result.issues.add(path)
    }

    private fun keepMissing() {
        result.keptMissing++
        result.skipped++
    }

    private fun paired(state: Properties) = state["local"] != null && state["remote"] != null
    private fun canPropagate(missingPhone: Boolean) = deletes &&
        (direction == Direction.BOTH || (missingPhone && direction == Direction.UP) ||
            (!missingPhone && direction == Direction.DOWN))

    // Directory indexes let us retire the old stamps when both sides disappear.
    // A later file with the same name then starts a new lifecycle.
    private fun children(state: Properties) = state.getProperty("children").orEmpty()
        .split('\n').filter { it.isNotEmpty() }

    private fun forget(path: String) {
        if (path.endsWith('/')) children(book.load(path)).forEach { forget(path + it) }
        val state = book.load(path)
        if (state["swap"] != null) return
        book.retire(path, state)
        book.forget(path)
    }

    private fun visit(a: File, b: File, prefix: String, depth: Int, hasA: Boolean, hasB: Boolean,
                      makePair: () -> Unit) {
        require(depth < 96) { "目录过深，已停止" }
        report(Transfer(prefix, 0, 0, 0, "扫描目录"))
        val left = if (hasA) entries(phone, a) else emptyMap()
        val right = if (hasB) entries(server, b) else emptyMap()
        val names = (left.keys + right.keys).sorted()
        val index = prefix.ifEmpty { "/" }
        val previous = book.load(index)
        // Files and directories have different lifetimes even if a name is
        // reused. Retain both keys temporarily if the two sides disagree.
        val members = buildSet {
            for (name in names) {
                listOfNotNull(left[name], right[name]).forEach { add(if (it.folder) "$name/" else name) }
            }
        }
        for (old in children(previous)) if (old !in members) forget(prefix + old)
        // Persist the membership before the first byte is written. If the first
        // run stops mid-file and its source disappears, forget() can retire the
        // exact old part. Only commit a new generation after a successful scan.
        val inventory = members.joinToString("\n")
        if (inventory != previous.getProperty("children") && members.isNotEmpty()) {
            book.save(index, Properties().apply {
                putAll(previous)
                setProperty("children", inventory)
            })
        }

        // Upload maintains the source hierarchy, including previously synced empty folders.
        var complete = hasA && hasB
        fun ensurePair() {
            if (!complete) {
                makePair()
                if (!hasA) phone.mkdir(a)
                if (!hasB) server.mkdir(b)
                complete = true
            }
        }
        if ((names.isEmpty() && previous.isEmpty) || (direction == Direction.UP && !hasB)) ensurePair()
        for (name in names) {
            check()
            val path = prefix + name
            var l = left[name]
            var r = right[name]
            if (l?.reparse == true || r?.reparse == true || (l != null && r != null && l.folder != r.folder)) {
                conflict(path)
                continue
            }
            val key = if (l?.folder == true || r?.folder == true) "$path/" else path
            val state = book.load(key)
            if (key == path && state["swap"] != null) {
                val phoneTarget = state.getProperty("version").startsWith("false:")
                val target = File(if (phoneTarget) a else b, name)
                if (!recover(path, state, phoneTarget, target)) {
                    conflict(path)
                    continue
                }
                if (phoneTarget) l = phone.stat(target)?.let { Entry(target, false, it.size, it.modified) }
                else r = server.stat(target)?.let { Entry(target, false, it.size, it.modified) }
            }
            val missing = l == null || r == null
            val item = requireNotNull(l ?: r)
            val absentFile = File(if (l == null) a else b, name)
            if (missing && canPropagate(l == null) && state["generation"] == generation &&
                (item.folder || paired(state))) {
                val saved = state[if (l != null) "local" else "remote"]
                if (state["part"] != null || (!item.folder && saved != item.stamp().toString())) {
                    conflict(path)
                } else pending.add(Removal(path, item, l != null, absentFile))
                continue
            }
            if ((l == null && !download) || (r == null && !upload)) continue
            if (item.folder) {
                visit(File(a, name), File(b, name), key, depth + 1, l != null, r != null, ::ensurePair)
                continue
            }
            val ls = l?.stamp()
            val rs = r?.stamp()
            if (direction == Direction.ADD) {
                if (r != null) {
                    val hash = if (state["part"] != null && ls != null && ls.size == r.size)
                        identical(l.file, r.file, ls.size) else null
                    if (hash != null) {
                        record(path, requireNotNull(ls), r.stamp(), hash, published = false)
                    } else if (!paired(state) && state["seen"] == null) {
                        // A pre-existing name is reserved, even if someone removes it on the server.
                        state.setProperty("seen", ls.toString())
                        book.save(path, state)
                    }
                    if (ls != null && ls.size != r.size) conflict(path) else result.skipped++
                    continue
                }
                if (paired(state) || state["seen"] != null) {
                    keepMissing()
                    continue
                }
            }

            val lc = ls?.toString() != state.getProperty("local")
            val rc = rs?.toString() != state.getProperty("remote")
            if (missing && paired(state) && direction != Direction.UP) {
                // UP must republish an absent target even when the phone's stamp is unchanged.
                // ADD has its own no-refill rule above. Keep DOWN and BOTH independent.
                val unchanged = if (l != null) !lc else !rc
                if (unchanged) { keepMissing(); continue }
                if (direction == Direction.BOTH) { conflict(path); continue }
            }
            val up = when {
                l == null -> false
                r == null -> true
                !lc && !rc -> {
                    if (state["sha256"] == null || state["generation"] != generation || state["part"] != null) {
                        val hash = if (ls!!.size == rs!!.size) identical(l.file, r.file, ls.size) else null
                        if (hash == null) {
                            conflict(path)
                            continue
                        }
                        record(path, ls, rs, hash, published = false)
                    }
                    result.skipped++
                    continue
                }
                lc && !rc && upload -> true
                !lc && rc && download -> false
                else -> {
                    val hash = if (ls!!.size >= 0 && ls.size == rs!!.size) identical(l.file, r.file, ls.size) else null
                    if (hash != null) {
                        record(path, ls, requireNotNull(rs), hash, published = false)
                        result.skipped++
                    } else conflict(path)
                    continue
                }
            }
            val src = if (up) phone else server
            val dst = if (up) server else phone
            val from = if (up) l!! else r!!
            val target = File(if (up) b else a, name)
            val expected = if (up) rs else ls
            require(from.size >= 0) { "服务器未提供文件大小：$path" }
            ensurePair()
            val (after, hash) = transfer(path, src, from, dst, target, expected, state, up) ?: continue
            if (up) record(path, from.stamp(), after, hash) else record(path, after, from.stamp(), hash)
            result.copied++
        }
        val next = Properties().apply {
            setProperty("children", inventory)
            if (complete) setProperty("generation", generation)
        }
        if (previous != next) book.save(index, next)
    }

    private fun record(path: String, a: Stamp, b: Stamp, hash: String, published: Boolean = true) {
        val local = File(phone.base, path)
        require(phone.stat(local) == a) { "保存同步记录时手机文件已变化，请重新同步" }
        if (!published) book.retire(path, book.load(path))
        book.save(path, Properties().apply {
            setProperty("local", a.toString())
            setProperty("remote", b.toString())
            setProperty("generation", generation)
            setProperty("sha256", hash)
        })
    }

    // Only small pre-0.7.2 samples covered the complete file.
    private fun baseline(state: Properties, size: Long) = state.getProperty("sha256")
        ?: state.getProperty("sample")?.takeIf { size in 0L..98304L }

    private fun unchangedTree(folder: SyncFolder, item: Entry, path: String, onPhone: Boolean, depth: Int,
                              verified: MutableSet<Entry>, hashes: MutableMap<File,String>): Boolean {
        check()
        if (depth >= 96 || item.reparse) return false
        val state = book.load(if (item.folder) "$path/" else path)
        if (state["generation"] != generation || state["part"] != null) return false
        verified.add(item)
        if (!item.folder) {
            val before = state[if (onPhone) "local" else "remote"]
            val expected = baseline(state, item.size) ?: return false
            hashes[item.file] = expected
            return paired(state) && before == item.stamp().toString() && folder.stat(item.file) == item.stamp() &&
                expected == folder.digest(item.file, item.size, check) && folder.stat(item.file) == item.stamp()
        }
        return folder.list(item.file, requireSelf = true).all { child ->
            if (!visible(child.name)) false
            else unchangedTree(folder, child, "$path/${validSegment(child.name)}", onPhone, depth + 1, verified, hashes)
        }
    }

    private fun archive(removal: Removal) {
        check()
        val (path, item, onPhone, missing) = removal
        val survivor = if (onPhone) phone else server
        val absent = if (onPhone) server else phone
        report(Transfer(path, 0, 0, 0, "核对删除"))
        val verified = mutableSetOf<Entry>()
        val hashes = mutableMapOf<File,String>()
        if (!unchangedTree(survivor, item, path, onPhone, 0, verified, hashes) || !absent.absent(missing, item.folder)) {
            conflict(path)
            return
        }
        check()
        if (trashPolicy.enabled) {
            trash.commit(trash.stage(onPhone, item, path, TrashKind.DELETED, verified, expected = hashes))
        } else trash.permanent(onPhone, item, verified, hashes)
        forget(if (item.folder) "$path/" else path)
        result.archived++
        if (result.archivedPaths.size < 6) result.archivedPaths.add((if (onPhone) "手机" else "服务器") + " · " + path)
    }

    private fun identical(a: File, b: File, size: Long): String? {
        if (size < 0) return null
        val hash = phone.digest(a, size, check)
        return hash.takeIf { it == server.digest(b, size, check) }
    }

    // The journal is durable before the first MOVE. Never infer a deletion from
    // the brief interval in which the old name is parked and the new one is absent.
    private fun recover(path: String, state: Properties, onPhone: Boolean, target: File): Boolean {
        val dst = if (onPhone) phone else server
        val swap = state.getProperty("swap")
        val current = dst.stat(target)
        val receipt = if (swap == "local") null else trash.items().singleOrNull {
            it.id == swap && it.path == path && it.phone == onPhone && it.kind == TrashKind.VERSION
        }
        val old = if (swap == "local") File(target.parentFile, ".isles-old-${state.getProperty("part")}-" + target.name.takeLast(48))
            else receipt?.let { File(File(dst.base, ".isles-trash"), it.storedName) }
        val previous = old?.let { dst.stat(it) }
        if (previous != null && dst.digest(old, previous.size, check) != baseline(state, previous.size)) return false
        if (current == null) {
            if (previous == null || receipt?.committed == true) return false
            if (receipt != null) trash.rollback(receipt, target) else dst.move(old, target)
        } else {
            val hash = dst.digest(target, current.size, check)
            if (hash == state["publish"]) {
                if (receipt != null && previous != null) trash.commit(receipt)
                else if (previous != null) dst.eraseOne(Entry(old, false, previous.size, previous.modified))
                val source = state.getProperty("version").split(':')
                state[if (onPhone) "remote" else "local"] = "${source[1]}:${source[2]}"
                state[if (onPhone) "local" else "remote"] = current.toString()
                state["sha256"] = hash
                listOf("part", "version", "whole", "confirmed").forEach { state.remove(it) }
            } else if (previous != null || hash != baseline(state, current.size)) return false
        }
        state.remove("swap")
        state.remove("publish")
        book.save(path, state)
        return true
    }

    private fun transfer(path: String, src: SyncFolder, input: Entry, dst: SyncFolder, target: File,
                         expected: Stamp?, state: Properties, up: Boolean): Pair<Stamp, String>? {
        val source = input.file
        val size = input.size
        val version = "$up:${input.stamp()}:$expected"
        val parent = requireNotNull(target.parentFile)
        val dav = dst.volume as? DavVolume
        var id = state.getProperty("part")?.takeIf { state.getProperty("version") == version }
        if (id == null) {
            book.retire(path, state)
            id = UUID.randomUUID().toString()
            state.setProperty("version", version)
            state.setProperty("part", id)
            state.remove("whole")
            state.remove("confirmed")
            book.save(path, state)
        }
        var temp = File(parent, ".isles-$id.part")
        var part = dst.stat(temp)
        val smb = dst.volume as? SmbVolume
        val physical = part?.size ?: 0L
        var start = if (smb != null) confirmedPrefix(state,physical) else physical
        val downloaded = if (up) null else MessageDigest.getInstance("SHA-256")
        val davSource = src.volume as? DavVolume
        val sourceVersion = DavVersion(size)
        if (start > 0) report(Transfer(path, 0, size, start, "校验断点"))
        if (physical !in 0..size || start !in 0..physical ||
            start > 0 && src.digest(source, start, check, davVersion = sourceVersion) != dst.digest(temp, start, check, downloaded)) {
            downloaded?.reset()
            book.retire(path, state)
            // Never splice bytes from a different revision, even if timestamps were preserved.
            id = UUID.randomUUID().toString()
            state.setProperty("part", id)
            state.remove("confirmed")
            book.save(path, state)
            temp = File(parent, ".isles-$id.part")
            part = null
            start = 0L
        }
        if (dav != null && size > buffer.size && start == 0L && state["whole"] == null) {
            if (!dav.supportsAppend(File(parent, ".isles-probe-${UUID.randomUUID()}.part"), byteArrayOf(65, 66))) {
                state.setProperty("whole", "yes")
                book.save(path, state)
            }
        }
        val whole = dav != null && (size <= buffer.size || state["whole"] == "yes")
        if (whole && (start < size || part == null)) {
            if (part != null) {
                book.retire(path, state)
                id = UUID.randomUUID().toString()
                state.setProperty("part", id)
                book.save(path, state)
                temp = File(parent, ".isles-$id.part")
            }
            result.whole++
            report(Transfer(path, 0, size, 0, "WebDAV 整文件上传"))
            dav!!.upload(source, temp, check)
            result.written += size
        } else if (start < size || part == null) {
            result.resumed += start
            val note = if (up) "上传" else "下载"
            report(Transfer(path, start, size, start, note))
            // A concurrent write may extend EOF before earlier blocks arrive.
            // Persist only the flushed prefix, and overwrite any speculative tail.
            val track = smb != null && (smb.parallel(size) || state.containsKey("confirmed"))
            fun checkpoint(pos: Long) {
                state.setProperty("confirmed",pos.toString())
                book.save(path,state)
            }
            if (track) checkpoint(start)
            val inputReader = davSource?.versionedReader(source, sourceVersion) ?: src.transferReader(source,size,start)
            inputReader.use { reader ->
                val output = if (track) requireNotNull(smb).stagedSink(temp,part?.size ?: 0L,part != null,size)
                    else dst.sink(temp, start, part != null)
                output.use { sink ->
                    var pos = start
                    var flushed = start
                    while (pos < size) {
                        val n = minOf(buffer.size.toLong(), size - pos).toInt()
                        reader.fill(pos, buffer, n, check)
                        check()
                        downloaded?.update(buffer, 0, n)
                        sink.write(pos, buffer, n)
                        pos += n
                        result.written += n
                        if (pos - flushed >= 4 * 1024 * 1024 || pos == size) {
                            sink.flush()
                            if (track) checkpoint(pos)
                            flushed = pos
                        }
                        val count = (sink as? ParallelSmbSink)?.count ?: 1
                        report(Transfer(path, pos, size, start,if (count > 1) "$note · SMB ×$count" else note))
                    }
                }
            }
        } else result.resumed += size
        check()
        report(Transfer(path, size, size, start, "校验完整文件"))
        val hash = downloaded?.finishHash() ?: src.digest(source, size, check)
        require(dst.stat(temp)?.size == size && dst.digest(temp, size, check) == hash) { "传输校验未通过：$path" }
        require(src.stat(source) == input.stamp()) { "源文件已变化，下次重新比对：$path" }
        require(dst.stat(target) == expected) { "目标在传输时被修改，已保留：$path" }
        check()
        val old = File(parent, ".isles-old-$id-" + target.name.takeLast(48))
        val original = expected?.let { Entry(target, false, it.size, it.modified) }
        var receipt: TrashItem? = null
        if (original != null) {
            val oldHash = dst.digest(target, original.size, check)
            if (baseline(state, original.size) != oldHash) {
                conflict(path)
                return null
            }
            val swap = if (trashPolicy.enabled) UUID.randomUUID().toString() else "local"
            state.setProperty("swap", swap)
            state.setProperty("publish", hash)
            book.save(path, state)
            if (trashPolicy.enabled) receipt = trash.stage(!up, original, path, TrashKind.VERSION, id = swap,
                expected = mapOf(target to oldHash))
            else dst.move(target, old)
        }
        try {
            dst.move(temp, target)
            val after = requireNotNull(dst.stat(target)) { "无法核对完成文件：$path" }
            require(after.size == size) { "完成文件长度不符：$path" }
            if (receipt != null) trash.commit(receipt)
            else if (original != null) dst.eraseOne(original.copy(file = old))
            return after to hash
        } catch (e: Exception) {
            if (original != null) runCatching {
                if (receipt != null) trash.rollback(receipt, target)
                else if (dst.stat(target) == null) dst.move(old, target)
            }
            throw e
        }
    }
}

internal fun confirmedPrefix(state: Properties, length: Long): Long {
    val saved = state.getProperty("confirmed") ?: return length
    return saved.toLongOrNull()?.takeIf { it in 0..length } ?: 0L
}
