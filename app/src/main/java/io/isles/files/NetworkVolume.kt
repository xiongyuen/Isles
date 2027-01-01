package io.isles.files

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

enum class Protocol(val title: String, val example: String) {
    SMB("SMB", "例如 192.168.1.10，登录后自动列出共享文件夹"),
    DAV("WebDAV", "局域网 IP 默认使用 HTTP 8888，也可输入 IP:端口 或完整网址")
}

fun validSegment(name: String): String {
    require(name.isNotBlank() && name != "." && name != ".." && name.none {
        it == '/' || it == '\\' || it.code < 32
    }) { "不支持的文件名" }
    return name
}

fun pump(input: InputStream, output: OutputStream, check: () -> Unit) {
    val buffer = ByteArray(128 * 1024)
    while (true) {
        check()
        val n = input.read(buffer)
        if (n == -1) return
        output.write(buffer, 0, n)
    }
}

abstract class NetworkVolume(val protocol: Protocol) : Closeable {
    // These are navigation keys only. A remote path is never opened as a local file.
    val root = File("/isles-volumes/${UUID.randomUUID()}")
    abstract val title: String
    fun owns(file: File) = file.toPath().startsWith(root.toPath())
    protected fun segments(file: File): List<String> {
        require(owns(file) && file.normalize() == file)
        return if (file == root) emptyList() else file.relativeTo(root).path.split(File.separatorChar).map(::validSegment)
    }
    abstract fun list(dir: File): List<Entry>
    abstract fun read(file: File, output: OutputStream, check: () -> Unit)
    abstract fun reader(file: File): RemoteReader
    abstract fun upload(source: File, dest: File, check: () -> Unit)
    abstract fun mkdir(dir: File)
    abstract fun syncStat(file: File): Stamp?
    abstract fun syncMove(from: File, to: File)
    abstract fun syncSink(file: File, offset: Long, existing: Boolean): SyncSink

    // The private cache can have a different canonical path from Android's app data alias.
    // Never treat this directory as a user-selected external storage destination.
    fun cacheForOpen(entry: Entry, parent: File, check: () -> Unit): File {
        require(!entry.folder && owns(entry.file))
        val name = validSegment(entry.name)
        val base = parent.canonicalFile
        if (!base.isDirectory && !base.mkdirs() && !base.isDirectory) throw IOException("无法创建预览缓存")
        if (entry.size > base.usableSpace && base.usableSpace > 0) throw IOException("手机可用空间不足，无法缓存此文件")
        check()
        val dir = Files.createTempDirectory(base.toPath(), "open-").toFile()
        val target = File(dir, name)
        try {
            require(target.canonicalFile.parentFile == dir.canonicalFile)
            Files.newOutputStream(target.toPath(), CREATE_NEW, WRITE).buffered().use { out ->
                read(entry.file, out, check)
            }
            check()
            if (entry.size >= 0 && target.length() != entry.size) throw IOException("缓存未完成或源文件已变化，请刷新后重试")
            return target
        } catch (e: Throwable) {
            target.delete()
            dir.delete()
            throw e
        }
    }

    fun download(file: File, local: LocalFiles, dest: File, check: () -> Unit) {
        val made = ArrayList<File>()
        fun visit(item: Entry, dir: File, depth: Int) {
            check()
            require(depth < 96) { "目录层级过深" }
            val target = local.newTarget(dir, validSegment(item.name))
            if (item.folder) {
                Files.createDirectory(target.toPath())
                made.add(target)
                for (child in list(item.file)) visit(child, target, depth + 1)
            } else {
                Files.newOutputStream(target.toPath(), CREATE_NEW, WRITE).use { out ->
                    made.add(target)
                    read(item.file, out, check)
                }
                if (item.size >= 0 && target.length() != item.size) throw IOException("文件大小发生变化，请重试")
            }
        }
        try {
            val item = list(requireNotNull(file.parentFile)).firstOrNull { it.file == file }
                ?: throw IOException("服务器上找不到该项目")
            visit(item, dest, 0)
        } catch (failure: Exception) {
            made.asReversed().forEach { runCatching { Files.deleteIfExists(it.toPath()) } }
            throw failure
        }
    }

    fun send(file: File, local: LocalFiles, dest: File, check: () -> Unit) {
        fun visit(src: File, dir: File, depth: Int) {
            check()
            require(depth < 96) { "目录层级过深" }
            local.verify(src)
            val target = File(dir, validSegment(src.name))
            if (src.isDirectory) {
                mkdir(target)
                for (item in local.list(src)) visit(item.file, target, depth + 1)
            } else {
                if (!src.isFile) throw IOException("无法读取本地文件")
                upload(src, target, check)
            }
        }
        visit(file, dest, 0)
    }
}
