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

    fun list(dir: File) = volume?.list(dir) ?: local!!.list(dir)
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
        val members = names.map { name ->
            if (left[name]?.folder == true || right[name]?.folder == true) "$name/" else name
        }.toSet()
        for (old in children(previous)) {
            if (old !in members && old.removeSuffix("/") !in left && old.removeSuffix("/") !in right)
                forget(prefix + old)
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
            val l = left[name]
            val r = right[name]
            if (l?.reparse == true || r?.reparse == true || (l != null && r != null && l.folder != r.folder)) {
                conflict(path)
                continue
            }
            val missing = l == null || r == null
            val item = requireNotNull(l ?: r)
            val key = if (item.folder) "$path/" else path
            val state = book.load(key)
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
                    if (state["part"] != null && ls != null && ls.size == r.size && identical(l.file, r.file, ls.size)) {
                        record(path, ls, r.stamp())
                    } else if (!paired(state) && state["seen"] == null) {
                        // A pre-existing name is reserved, even if someone removes it on the server.
                        state.setProperty("seen", ls.toString())
                        book.save(path, state)
                    }
                    result.skipped++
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
                    if (state["generation"] != generation || state["part"] != null) record(path, ls!!, rs!!)
                    result.skipped++
                    continue
                }
                lc && !rc && upload -> true
                !lc && rc && download -> false
                else -> {
                    if (ls!!.size >= 0 && ls.size == rs!!.size && identical(l.file, r.file, ls.size)) {
                        record(path, ls, rs)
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
            val after = transfer(path, src, from, dst, target, expected, state, up)
            if (up) record(path, from.stamp(), after) else record(path, after, from.stamp())
            result.copied++
        }
        val next = Properties().apply {
            setProperty("children", members.joinToString("\n"))
            if (complete) setProperty("generation", generation)
        }
        if (previous != next) book.save(index, next)
    }

    private fun record(path: String, a: Stamp, b: Stamp) {
        val local = File(phone.base, path)
        val sample = if (deletes) fingerprint(phone, local, a.size) else null
        if (sample != null) require(phone.stat(local) == a) { "保存同步记录时手机文件已变化，请重新同步" }
        book.save(path, Properties().apply {
            setProperty("local", a.toString())
            setProperty("remote", b.toString())
            setProperty("generation", generation)
            if (sample != null) setProperty("sample", sample)
        })
    }

    // A network server may round mtimes to seconds. Capture from the phone just
    // once per revision. The remote copy is sampled only when a deletion is pending.
    private fun fingerprint(folder: SyncFolder, file: File, size: Long): String {
        require(size >= 0)
        val digest = MessageDigest.getInstance("SHA-256")
        val n = if (size <= 96 * 1024) size.toInt() else 32 * 1024
        if (n > 0) folder.reader(file).use { reader ->
            val offsets = if (size == n.toLong()) listOf(0L) else listOf(0L, (size - n) / 2, size - n)
            for (pos in offsets) {
                reader.fill(pos, buffer, n, check)
                digest.update(buffer, 0, n)
            }
        }
        return java.util.Base64.getEncoder().encodeToString(digest.digest())
    }

    private fun unchangedTree(folder: SyncFolder, item: Entry, path: String, onPhone: Boolean, depth: Int,
                              verified: MutableSet<Entry>): Boolean {
        check()
        if (depth >= 96 || item.reparse) return false
        val state = book.load(if (item.folder) "$path/" else path)
        if (state["generation"] != generation || state["part"] != null) return false
        verified.add(item)
        if (!item.folder) {
            val before = state[if (onPhone) "local" else "remote"]
            return paired(state) && before == item.stamp().toString() && folder.stat(item.file) == item.stamp() &&
                state["sample"] == fingerprint(folder, item.file, item.size) && folder.stat(item.file) == item.stamp()
        }
        return folder.list(item.file).all { child ->
            if (!visible(child.name)) false
            else unchangedTree(folder, child, "$path/${validSegment(child.name)}", onPhone, depth + 1, verified)
        }
    }

    private fun archive(removal: Removal) {
        check()
        val (path, item, onPhone, missing) = removal
        val survivor = if (onPhone) phone else server
        val absent = if (onPhone) server else phone
        report(Transfer(path, 0, 0, 0, "核对删除"))
        val verified = mutableSetOf<Entry>()
        if (!unchangedTree(survivor, item, path, onPhone, 0, verified) || !absent.absent(missing, item.folder)) {
            conflict(path)
            return
        }
        check()
        if (trashPolicy.enabled) {
            trash.commit(trash.stage(onPhone, item, path, TrashKind.DELETED, verified))
        } else trash.permanent(onPhone, item, verified)
        forget(if (item.folder) "$path/" else path)
        result.archived++
        if (result.archivedPaths.size < 6) result.archivedPaths.add((if (onPhone) "手机" else "服务器") + " · " + path)
    }

    private fun identical(a: File, b: File, size: Long): Boolean {
        val other = ByteArray(buffer.size)
        phone.reader(a).use { left ->
            server.transferReader(b,size).use { right ->
                var pos = 0L
                while (pos < size) {
                    val n = minOf(buffer.size.toLong(), size - pos).toInt()
                    left.fill(pos, buffer, n, check)
                    right.fill(pos, other, n, check)
                    if ((0 until n).any { buffer[it] != other[it] }) return false
                    pos += n
                }
            }
        }
        return true
    }

    private fun matchesTail(src: SyncFolder, file: File, dst: SyncFolder, part: File, end: Long): Boolean {
        if (end == 0L) return true
        val n = minOf(end, 32768L).toInt()
        val a = ByteArray(n)
        val b = ByteArray(n)
        val positions = if (end > 2L * buffer.size) listOf(0L, end / 2, end - n) else listOf(end - n)
        return src.reader(file).use { left ->
            dst.reader(part).use { right ->
                positions.all { pos ->
                    left.fill(pos, a, n, check)
                    right.fill(pos, b, n, check)
                    a.contentEquals(b)
                }
            }
        }
    }

    private fun transfer(path: String, src: SyncFolder, input: Entry, dst: SyncFolder, target: File,
                         expected: Stamp?, state: Properties, up: Boolean): Stamp {
        val source = input.file
        val size = input.size
        val version = "$up:${input.stamp()}:$expected"
        val parent = requireNotNull(target.parentFile)
        val dav = dst.volume as? DavVolume
        var id = state.getProperty("part")?.takeIf { state.getProperty("version") == version }
        if (id == null) {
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
        if (physical !in 0..size || start !in 0..physical || (start > 0 && !matchesTail(src, source, dst, temp, start))) {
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
            src.transferReader(source,size,start).use { reader ->
                val output = if (track) requireNotNull(smb).stagedSink(temp,part?.size ?: 0L,part != null,size)
                    else dst.sink(temp, start, part != null)
                output.use { sink ->
                    var pos = start
                    var flushed = start
                    while (pos < size) {
                        val n = minOf(buffer.size.toLong(), size - pos).toInt()
                        reader.fill(pos, buffer, n, check)
                        check()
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
        require(dst.stat(temp)?.size == size && matchesTail(src, source, dst, temp, size)) { "传输校验未通过：$path" }
        require(src.stat(source) == input.stamp()) { "源文件已变化，下次重新比对：$path" }
        require(dst.stat(target) == expected) { "目标在传输时被修改，已保留：$path" }
        check()
        val old = File(parent, ".isles-old-$id-" + target.name.takeLast(48))
        val original = expected?.let { Entry(target, false, it.size, it.modified) }
        val receipt = if (original != null && trashPolicy.enabled)
            trash.stage(!up, original, path, TrashKind.VERSION) else null
        if (original != null && receipt == null) dst.move(target, old)
        try {
            dst.move(temp, target)
            val after = requireNotNull(dst.stat(target)) { "无法核对完成文件：$path" }
            require(after.size == size) { "完成文件长度不符：$path" }
            if (receipt != null) trash.commit(receipt)
            else if (original != null) dst.eraseOne(original.copy(file = old))
            return after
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
