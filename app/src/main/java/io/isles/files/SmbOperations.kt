package io.isles.files

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException

internal enum class CopyStep(val title: String) {
    SERVER("服务器内复制"), RELAY("手机中转"), TRANSFER("传输文件"), VERIFY("校验副本")
}

internal data class CopyProgress(val step: CopyStep, val file: String, val done: Long, val total: Long,
                                 val speed: Long)

/** One selected file or tree. The caller refreshes both panes after the batch. */
internal class SmbOperations(private val local: LocalFiles, private val check: () -> Unit) {
    // Snapshot before changing anything. Never traverse a directory that appeared
    // during a copy, and never recursively delete a newly added child.
    internal fun snapshot(item: Entry, smb: SmbVolume?): List<Entry> {
        val entries = mutableListOf<Entry>()
        fun visit(entry: Entry, depth: Int) {
            check()
            require(depth < 96) { "目录层级过深" }
            require(!entry.reparse) { "目录含有链接或重解析点，未操作" }
            if (smb == null) local.verify(entry.file)
            else require(smb.editable(entry.file)) { "不能修改共享入口" }
            entries.add(entry)
            if (entry.folder) {
                val children = smb?.list(entry.file) ?: local.list(entry.file)
                for (child in children.sortedBy { it.name }) {
                    require(child.file.parentFile == entry.file)
                    visit(child, depth + 1)
                }
            }
        }
        // Files are checked by stat immediately before reading. Avoid listing an
        // entire camera directory for each selected photo.
        if (item.folder) {
            val parent = requireNotNull(item.file.parentFile)
            val current = (smb?.list(parent) ?: local.list(parent)).firstOrNull { it.file == item.file }
            require(item == current) { "原项目已变化，请刷新后重新选择" }
        }
        visit(item, 0)
        return entries
    }

    private fun erase(items: List<Entry>, smb: SmbVolume?) {
        for (item in items.asReversed()) {
            check()
            if (smb != null) smb.deleteOne(item)
            else if (item.folder) {
                local.verify(item.file)
                require(item.file.isDirectory) { "原文件夹已变化" }
                Files.delete(item.file.toPath()) // fails if another child was added
            } else local.deleteRecent(item)
        }
    }

    fun delete(smb: SmbVolume, item: Entry, confirmed: List<Entry>? = null) {
        require(smb.editable(item.file)) { "不能删除共享入口" }
        val entries = if (item.folder) snapshot(item, smb) else listOf(item)
        require(confirmed == null || confirmed == entries) { "确认后内容已变化，未删除" }
        erase(entries, smb)
    }

    @JvmOverloads
    fun paste(item: Entry, source: SmbVolume?, dir: File, destination: SmbVolume?, move: Boolean,
              published: (Entry) -> Unit = {},
              report: (CopyProgress) -> Unit = {}): File {
        check()
        require(source != null || destination != null)
        require(!item.reparse) { "不支持移动或复制链接" }
        if (source != null) require(source.editable(item.file)) { "请先进入共享，选择其中的文件或文件夹" }
        val target = destination?.child(dir, item.name) ?: local.newTarget(dir, item.name)
        val withinShare = source != null && source === destination && source.sameShare(item.file, dir)
        if (source != null && destination != null) {
            source.checkDestination(item, destination, target)
            if (move && withinShare) {
                source.move(item, target)
                return target
            }
        }

        val entries = snapshot(item, source)
        val src = SyncFolder(if (source == null) local.root else requireNotNull(item.file.parentFile), source)
        val dst = SyncFolder(if (destination == null) local.root else dir, destination)
        val partName = ".isles-paste-${UUID.randomUUID()}.part"
        val staging = destination?.child(dir, partName) ?: local.newTarget(dir, partName)
        val created = mutableListOf<Pair<File, Boolean>>()
        var copiedFile: Entry? = null
        // Cross-volume moves must recheck the source bytes after the copy. On
        // some servers independent updates can have the same timestamp and size.
        val copied = mutableMapOf<File, Pair<Stamp,String>>()
        val buffer by lazy { ByteArray(512 * 1024) }
        fun meter(entry: Entry, step: CopyStep): (Long) -> Unit {
            val start = System.nanoTime()
            var last = 0L
            return { done ->
                val elapsed = (System.nanoTime() - start) / 1_000_000
                if (done == 0L || done == entry.size || elapsed - last >= 250) {
                    last = elapsed
                    val speed = if (elapsed < 500) 0L else (done * 1000.0 / elapsed).toLong()
                    report(CopyProgress(step, entry.name, done, entry.size, speed))
                }
            }
        }
        fun transfer(folder: SyncFolder, file: File, entry: Entry, sink: SyncSink?): ByteArray {
            val size = entry.size
            val step = when {
                sink == null -> CopyStep.VERIFY
                source != null && destination != null -> CopyStep.RELAY
                else -> CopyStep.TRANSFER
            }
            val progress = meter(entry, step)
            progress(0)
            val hash = MessageDigest.getInstance("SHA-256")
            folder.transferReader(file,size).use { reader ->
                var offset = 0L
                while (offset < size) {
                    check()
                    val n = reader.readAt(offset, buffer, 0, minOf(size - offset, buffer.size.toLong()).toInt())
                    if (n <= 0) throw IOException("文件读取中断")
                    sink?.write(offset, buffer, n)
                    hash.update(buffer, 0, n)
                    offset += n
                    progress(offset)
                }
            }
            return hash.digest()
        }
        try {
            for (entry in entries) {
                check()
                val file = entry.file
                val dest = if (entry == item) staging else File(staging, file.relativeTo(item.file).path)
                if (entry.folder) {
                    dst.mkdir(dest)
                    created.add(dest to true)
                } else {
                    require(entry.size >= 0) { "无法确定文件大小" }
                    val original = Stamp(entry.size, entry.modified)
                    if (!withinShare) require(src.stat(file) == original) { "源文件已变化" }
                    val output = when {
                        withinShare -> requireNotNull(destination).copySink(dest)
                        destination != null -> destination.stagedSink(dest,0,false,entry.size)
                        else -> dst.sink(dest,0,false)
                    }
                    val sent = output.use { sink ->
                        created.add(dest to false)
                        if (sink is SmbCopySink && sink.copyFrom(entry, check, meter(entry, CopyStep.SERVER))) {
                            sink.flush()
                            null
                        } else {
                            if (withinShare) require(src.stat(file) == original) { "源文件已变化" }
                            transfer(src, file, entry, sink).also { sink.flush() }
                        }
                    }
                    check()
                    val after = dst.stat(dest)
                    require(after != null && after.size == entry.size &&
                        (sent == null || sent.contentEquals(transfer(dst, dest, entry, null)))) { "副本校验失败，保留源文件" }
                    require(src.stat(file) == original) { "传输时源文件已变化" }
                    if (move) copied[file] = after to java.util.Base64.getEncoder().encodeToString(requireNotNull(sent))
                    if (withinShare && entry == item) copiedFile = entry.copy(file = target, modified = after.modified)
                }
            }
            check()
            // Publish only a verified copy. Both moves reject an existing name.
            if (item.folder && destination != null) destination.move(Entry(staging, true, 0, 0), target)
            else dst.move(staging, target)
        } catch (failure: Exception) {
            // Only remove the staging entries that this operation created, never the destination.
            for ((file, folder) in created.asReversed()) runCatching {
                if (destination == null) {
                    local.verify(file)
                    Files.deleteIfExists(file.toPath())
                } else {
                    val stamp = if (folder) Stamp(0, 0) else dst.stat(file) ?: return@runCatching
                    destination.deleteOne(Entry(file, folder, stamp.size, stamp.modified))
                }
            }
            throw failure
        }
        copiedFile?.let(published)
        if (move) {
            try {
                require(snapshot(item, source) == entries) { "移动期间源目录已变化" }
                for ((file, proof) in copied) {
                    check()
                    val dest = if (file == item.file) target else File(target, file.relativeTo(item.file).path)
                    require(dst.stat(dest) == proof.first &&
                        src.digest(file, proof.first.size, check) == proof.second) { "移动期间文件内容已变化" }
                }
                erase(entries, source)
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw IOException("目标已完整保存，源项目未全部移除（${e.message}）", e) }
        }
        return target
    }
}
