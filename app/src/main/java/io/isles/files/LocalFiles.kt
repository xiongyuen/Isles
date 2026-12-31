package io.isles.files

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.text.Collator
import java.util.Locale

data class Entry(val file: File, val folder: Boolean, val size: Long, val modified: Long,
                 val reparse: Boolean = false) {
    val name get() = file.name
}
enum class Order(val label: String) { NAME("名称"), DATE("修改时间"), SIZE("大小"), TYPE("类型") }

fun arrange(entries: List<Entry>, order: Order, descending: Boolean, hidden: Boolean, query: String): List<Entry> {
    val collator = Collator.getInstance(Locale.CHINA)
    val byName = Comparator<Entry> { a, b -> collator.compare(a.name, b.name) }
    val within = when (order) {
        Order.NAME -> byName
        Order.DATE -> compareBy<Entry> { it.modified }.then(byName)
        Order.SIZE -> compareBy<Entry> { it.size }.then(byName)
        Order.TYPE -> compareBy<Entry> { it.file.extension.lowercase() }.then(byName)
    }
    return entries.filter { (hidden || !it.name.startsWith('.')) && it.name.contains(query, true) }
        .sortedWith(compareByDescending<Entry> { it.folder }.then(if (descending) within.reversed() else within))
}

class LocalFiles(rootDir: File) {
    val root = rootDir.canonicalFile
    private fun checked(file: File, allowRoot: Boolean = false): File {
        val clean = file.absoluteFile.normalize()
        require(clean.toPath().startsWith(root.toPath()) && (allowRoot || clean != root)) { "路径超出内部存储范围" }
        require(clean.canonicalFile == clean && !Files.isSymbolicLink(clean.toPath())) { "暂不支持符号链接" }
        return clean
    }

    private fun directory(dir: File) = checked(dir, true).also {
        if (!it.isDirectory) throw IOException("无法访问文件夹，可能已移动或没有权限")
    }

    fun verify(file: File) { checked(file) }

    internal fun verifySelection(entry: Entry) {
        require(!entry.reparse && mark(entry.file).item == entry) { "原项目已变化，请刷新后重新选择" }
    }

    fun verifyRecent(entry: Entry): File {
        val file = checked(entry.file)
        require(!entry.folder && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) &&
            file.length() == entry.size && file.lastModified() == entry.modified) {
            "原文件已变更或移走，请刷新后重新选择"
        }
        return file
    }

    // A recent entry can become a directory between selection and confirmation.
    // Never use the recursive delete operation for these entries.
    fun deleteRecent(entry: Entry) {
        Files.delete(verifyRecent(entry).toPath())
    }

    fun newTarget(dir: File, name: String): File {
        require(name.isNotBlank() && name !in listOf(".", "..") &&
            name.none { it in "/\\:*?\"<>|" || it.code < 32 } && !name.endsWith('.') &&
            name == name.trim() && name.toByteArray().size <= 255) { "名称无效，请检查长度、空格和特殊字符" }
        val file = checked(File(directory(dir), name))
        if (Files.exists(file.toPath(), NOFOLLOW_LINKS)) throw IOException("已有同名项目「$name」，未覆盖")
        return file
    }

    fun list(dir: File): List<Entry> = (directory(dir).listFiles()
        ?: throw IOException("系统限制访问，或无法读取此目录")).map { file ->
        val folder = file.isDirectory
        Entry(file, folder, if (folder) 0L else file.length(), file.lastModified())
    }

    fun create(dir: File, name: String, folder: Boolean): File = newTarget(dir, name).also {
        if (folder) Files.createDirectory(it.toPath()) else Files.createFile(it.toPath())
    }

    fun transfer(source: File, destination: File, move: Boolean, name: String = source.name,
                 checkpoint: () -> Unit = {}): File {
        val from = checked(source)
        val to = newTarget(destination, name)
        require(!to.toPath().startsWith(from.toPath()) &&
            !to.path.startsWith(from.path + File.separator, ignoreCase = true)) { "不能放入文件夹自身或其子目录" }
        checkpoint()
        if (move) Files.move(from.toPath(), to.toPath()) else copy(from, to, checkpoint)
        return to
    }

    // Keep the public name absent until the whole operation succeeds. Cancellation
    // may only remove our own staging tree, never a new file at the final path.
    internal fun publishCopy(to: File, checkpoint: () -> Unit,
                             write: (File, (File) -> Unit) -> Unit) {
        val parent = requireNotNull(to.parentFile)
        val staging = newTarget(parent, ".isles-copy-${java.util.UUID.randomUUID()}.part")
        val created = mutableListOf<Mark>()
        try {
            write(staging) { file ->
                require(file.toPath().startsWith(staging.toPath()))
                created.add(mark(file))
            }
            checkpoint()
            require(created.isNotEmpty() && created.first().item.file == staging)
            for ((item, key) in created) {
                val current = mark(item.file)
                require(current.key == key && current.item.folder == item.folder) { "临时项目已被替换" }
            }
            Files.move(staging.toPath(), newTarget(parent, to.name).toPath())
        } catch (failure: Exception) {
            for ((item, key) in created.asReversed()) runCatching {
                val current = mark(item.file)
                if (current.key == key && current.item.folder == item.folder)
                    Files.delete(item.file.toPath())
            }
            throw failure
        }
    }

    private fun copy(from: File, to: File, checkpoint: () -> Unit) = publishCopy(to, checkpoint) { staging, created ->
        val buffer = ByteArray(128 * 1024)
        fun visit(src: File, dst: File, depth: Int) {
            checkpoint()
            require(depth < 128) { "目录层级过深" }
            val original = mark(src)
            if (original.item.folder) {
                val children = src.listFiles() ?: throw IOException("无法读取「${src.name}」")
                Files.createDirectory(dst.toPath())
                created(dst)
                for (child in children) visit(child, File(dst, child.name), depth+1)
            } else {
                src.inputStream().use { input ->
                    Files.newOutputStream(dst.toPath(), CREATE_NEW, WRITE).use { output ->
                        created(dst)
                        while (true) {
                            checkpoint()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
                require(dst.length() == original.item.size) { "源文件长度已变化" }
            }
            require(original == mark(src)) { "复制期间原项目已变化，请重试" }
        }
        visit(from, staging, 0)
    }

    internal data class Mark(val item: Entry, val key: Any?)
    private fun mark(file: File): Mark {
        val f = checked(file)
        val a = Files.readAttributes(f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(a.isDirectory || a.isRegularFile)
        return Mark(Entry(f,a.isDirectory,if (a.isDirectory) 0 else a.size(),a.lastModifiedTime().toMillis()),a.fileKey())
    }
    internal fun snapshot(entry: Entry): List<Mark> {
        val result = ArrayList<Mark>()
        fun visit(item: Entry, depth: Int) {
            require(depth < 128) { "目录太深，未删除" }
            val current = mark(item.file)
            require(current.item == item) { "所选项目已变化，请重新选择" }
            result.add(current)
            if (item.folder) list(item.file).sortedBy { it.name }.forEach { visit(it,depth+1) }
        }
        visit(entry,0)
        return result
    }
    internal fun deleteSnapshot(plan: List<Mark>) {
        require(snapshot(plan.first().item) == plan) { "确认后内容已变化，未删除" }
        for ((item,key) in plan.asReversed()) {
            val now = mark(item.file)
            require(now.key == key && (now.item == item || item.folder && now.item.folder)) { "项目已被替换" }
            Files.delete(item.file.toPath()) // a new child makes rmdir fail
        }
    }
    fun delete(file: File) = deleteSnapshot(snapshot(mark(file).item))
}
