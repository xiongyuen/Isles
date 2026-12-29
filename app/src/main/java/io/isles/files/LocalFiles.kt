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

    // Only remove paths created by this copy. Never recursively purge a destination on error.
    private fun copy(from: File, to: File, checkpoint: () -> Unit) {
        val created = ArrayList<File>()
        val buffer = ByteArray(128 * 1024)
        fun visit(src: File, dst: File) {
            checkpoint()
            checked(src)
            if (src.isDirectory) {
                val children = src.listFiles() ?: throw IOException("无法读取「${src.name}」")
                Files.createDirectory(dst.toPath())
                created.add(dst)
                for (child in children) visit(child, File(dst, child.name))
            } else {
                if (!src.isFile) throw IOException("无法读取「${src.name}」")
                src.inputStream().use { input ->
                    Files.newOutputStream(dst.toPath(), CREATE_NEW, WRITE).use { output ->
                        created.add(dst)
                        while (true) {
                            checkpoint()
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
        }
        try { visit(from, to) } catch (failure: Exception) {
            created.asReversed().forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
            throw failure
        }
    }

    fun delete(file: File) {
        val item = checked(file)
        if (item.isDirectory) {
            val children = item.listFiles() ?: throw IOException("无法读取「${item.name}」")
            children.forEach(::delete)
        }
        Files.delete(item.toPath())
    }
}
