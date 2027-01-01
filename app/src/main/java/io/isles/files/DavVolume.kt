package io.isles.files

import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

// Bare private IPv4 addresses use the local IIS profile. Never downgrade an explicit HTTPS URL.
fun davAddress(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty() || "://" in value) return value
    val hostPort = value.substringBefore('/')
    val host = hostPort.substringBefore(':')
    val octets = host.split('.').mapNotNull { it.toIntOrNull() }
    val privateIp = octets.size == 4 && octets.all { it in 0..255 } &&
        (octets[0] == 10 || (octets[0] == 192 && octets[1] == 168) ||
            (octets[0] == 172 && octets[1] in 16..31))
    if (privateIp && ':' !in hostPort) return "http://$host:8888" + value.removePrefix(host)
    val http = hostPort.substringAfterLast(':', "") in listOf("80", "8080", "8888")
    return (if (http) "http://" else "https://") + value
}

class DavVolume(address: String, user: String, password: String) : NetworkVolume(Protocol.DAV) {
    private val base = davAddress(address).trimEnd('/').plus("/").toHttpUrlOrNull()?.also {
        require(it.username.isEmpty() && it.password.isEmpty() && it.query == null && it.fragment == null) {
            "请单独填写账号和密码，地址中不要包含参数"
        }
    } ?: throw IllegalArgumentException("请填写以 https:// 或 http:// 开头的 WebDAV 地址")
    override val title = "WebDAV · ${base.host}"
    private val auth = if (user.isBlank()) null else Credentials.basic(user, password, Charsets.UTF_8)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .apply {
            // Preserve the URL, TLS hostname and DAV Destination while routing the socket.
            if (runCatching { virtualIp(base.host) }.isSuccess) {
                proxy(java.net.Proxy.NO_PROXY)
                socketFactory(FileSockets(base.host))
            }
        }
        .retryOnConnectionFailure(false).connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS).writeTimeout(35, TimeUnit.SECONDS).build()

    private fun url(file: File, folder: Boolean): HttpUrl {
        val path = segments(file)
        val builder = base.newBuilder()
        path.forEach { builder.addPathSegment(it) }
        if (folder && path.isNotEmpty()) builder.addPathSegment("")
        return builder.build()
    }

    private fun request(file: File, folder: Boolean = false) = Request.Builder().url(url(file, folder)).apply {
        auth?.let { header("Authorization", it) }
    }

    private fun execute(builder: Request.Builder, codes: Set<Int>, consume: (ResponseBody) -> Unit = {}) {
        client.newCall(builder.build()).execute().use { response ->
            if (response.code !in codes) throw IOException(when (response.code) {
                401 -> "服务器已响应，用户名或密码未通过验证"
                403 -> "服务器拒绝访问，请检查 WebDAV 授权规则或 HTTPS 要求"
                400 -> "WebDAV 拒绝了这个地址，请检查 IIS 站点绑定和主机名"
                500 -> "服务器配置错误，请检查 IIS 站点和目录权限"
                404 -> "服务器上找不到该路径"
                405, 409, 412 -> "项目重名、父目录不存在或服务器不允许此操作"
                in 300..399 -> "服务器要求重定向，请填写最终的 WebDAV 地址"
                else -> "WebDAV 请求失败（HTTP ${response.code}）"
            })
            consume(requireNotNull(response.body))
        }
    }

    override fun list(dir: File): List<Entry> {
        val body = """<?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/>
            <d:getlastmodified/></d:prop></d:propfind>""".toRequestBody("application/xml; charset=utf-8".toMediaType())
        val items = linkedMapOf<String, Entry>()
        val parent = url(dir, true)
        val prefix = parent.pathSegments.dropLast(1)
        val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
        execute(request(dir, true).method("PROPFIND", body).header("Depth", "1"), setOf(207)) { response ->
            val stream = response.source()
            if (stream.request(8L * 1024 * 1024 + 1)) throw IOException("目录响应超过 8 MB")
            val xml = stream.readUtf8().removePrefix("\uFEFF")
            require(!xml.contains("<!DOCTYPE", true) && !xml.contains("<!ENTITY", true)) { "目录包含不支持的 XML 声明" }
            val doc = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isExpandEntityReferences = false
            }.newDocumentBuilder().parse(InputSource(StringReader(xml)))
            require(doc.documentElement.localName == "multistatus") { "非 WebDAV 目录响应" }
            val records = doc.getElementsByTagNameNS("DAV:", "response")
            for (i in 0 until records.length) {
                val row = records.item(i) as Element
                fun value(key: String) = row.getElementsByTagNameNS("DAV:", key).item(0)?.textContent?.trim()
                val href = value("href") ?: continue
                val resolved = parent.resolve(href) ?: continue
                if (resolved.host != base.host || resolved.port != base.port || resolved.scheme != base.scheme) continue
                val parts = resolved.pathSegments.dropLastWhile { it.isEmpty() }
                if (parts.size != prefix.size + 1 || parts.dropLast(1) != prefix) continue
                val name = runCatching { validSegment(parts.last()) }.getOrNull() ?: continue
                val folder = row.getElementsByTagNameNS("DAV:", "collection").length > 0
                val time = value("getlastmodified")?.let { runCatching { format.parse(it)?.time }.getOrNull() } ?: 0L
                items[name] = Entry(File(dir, name), folder, value("getcontentlength")?.toLongOrNull() ?: -1L, time)
            }
        }
        return items.values.toList()
    }

    override fun read(file: File, output: OutputStream, check: () -> Unit) =
        execute(request(file).get(), setOf(200)) { pump(it.byteStream(), output, check) }

    override fun reader(file: File): RemoteReader = object : RemoteReader {
        override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
            val req = request(file).header("Range", "bytes=$pos-${pos + count - 1}")
                .header("Accept-Encoding", "identity").build()
            return client.newCall(req).execute().use { response ->
                if (response.code == 416) return -1
                val correctRange = response.code == 206 && response.header("Content-Range")
                    ?.startsWith("bytes $pos-", ignoreCase = true) == true
                if (!correctRange && !(pos == 0L && response.code == 200)) throw IOException("服务器不支持分段读取")
                val stream = requireNotNull(response.body).byteStream()
                var done = 0
                while (done < count) {
                    val n = stream.read(dest, offset + done, count - done)
                    if (n <= 0) break
                    done += n
                }
                if (done == 0) -1 else done
            }
        }
        override fun close() = Unit
    }

    override fun upload(source: File, dest: File, check: () -> Unit) {
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = source.length()
            override fun isOneShot() = true
            override fun writeTo(sink: BufferedSink) {
                source.inputStream().use { pump(it, sink.outputStream(), check) }
            }
        }
        execute(request(dest).header("If-None-Match", "*").put(body), setOf(201, 204, 200))
    }

    override fun mkdir(dir: File) = execute(request(dir, true).header("If-None-Match", "*")
        .method("MKCOL", null), setOf(201))

    override fun syncStat(file: File): Stamp? =
        client.newCall(request(file).head().build()).execute().use { response ->
            if (response.code == 404) return null
            if (response.code != 200) throw IOException("无法核对 WebDAV 文件，HTTP ${response.code}")
            val size = response.header("Content-Length")?.toLongOrNull() ?: throw IOException("服务器未返回文件长度")
            Stamp(size, response.headers.getDate("Last-Modified")?.time ?: 0L)
        }

    internal fun syncAbsent(file: File, directory: Boolean): Boolean =
        client.newCall(request(file, directory).head().build()).execute().use { response ->
            when (response.code) {
                404 -> true
                200, 204 -> false
                else -> throw IOException("无法确认 WebDAV 项目是否已删除，HTTP ${response.code}")
            }
        }

    internal fun archive(entry: Entry, target: File) {
        require(owns(entry.file) && owns(target) && entry.file != root && target != root)
        val req = request(entry.file, entry.folder)
            .header("Destination", url(target, entry.folder).toString()).header("Overwrite", "F")
        if (entry.modified > 0) {
            val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            date.timeZone = java.util.TimeZone.getTimeZone("GMT")
            req.header("If-Unmodified-Since", date.format(java.util.Date(entry.modified)))
        }
        execute(req.method("MOVE", null), setOf(201, 204))
    }

    internal fun eraseOne(entry: Entry) {
        require(owns(entry.file) && entry.file != root && !entry.reparse)
        if (entry.folder) require(list(entry.file).isEmpty()) { "文件夹内容已变更，未清理" }
        else require(syncStat(entry.file) == Stamp(entry.size, entry.modified)) { "文件已变更，未清理" }
        val req = request(entry.file, entry.folder)
        if (!entry.folder && entry.modified > 0) {
            val date = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            date.timeZone = java.util.TimeZone.getTimeZone("GMT")
            req.header("If-Unmodified-Since", date.format(java.util.Date(entry.modified)))
        }
        execute(req.delete(), setOf(200, 204))
    }

    override fun syncMove(from: File, to: File) {
        require(from.parentFile == to.parentFile)
        execute(request(from).header("Destination", url(to, false).toString())
            .header("Overwrite", "F").method("MOVE", null), setOf(201, 204))
    }

    // Test append semantics against a new, private staging file only. Some DAV servers
    // ignore Content-Range on PUT and replace the entire resource.
    private var ranges: Boolean? = null
    fun supportsAppend(temp: File, first: ByteArray): Boolean {
        ranges?.let { return it }
        putBlock(temp, 0, first, 1)
        val ok = try {
            putBlock(temp, 1, byteArrayOf(first[1]), 1)
            val result = ByteArray(2)
            syncStat(temp)?.size == 2L && reader(temp).use { it.readAt(0, result, 0, 2) } == 2 &&
                result[0] == first[0] && result[1] == first[1]
        } catch (e: IOException) {
            if (e is java.net.SocketException || e is java.io.InterruptedIOException) throw e
            false
        }
        execute(request(temp).delete(), setOf(200, 204))
        ranges = ok
        return ok
    }

    private fun putBlock(file: File, pos: Long, bytes: ByteArray, count: Int) {
        val req = request(file)
        if (pos == 0L) req.header("If-None-Match", "*")
        else req.header("Content-Range", "bytes $pos-${pos + count - 1}/*").header("If-Match", "*")
        execute(req.put(bytes.toRequestBody("application/octet-stream".toMediaType(), 0, count)), setOf(200,201,204))
        if (syncStat(file)?.size != pos + count) throw IOException("WebDAV 未按偏移写入，已停止，原文件未动")
    }

    override fun syncSink(file: File, offset: Long, existing: Boolean): SyncSink = object : SyncSink {
        override fun write(pos: Long, bytes: ByteArray, count: Int) = putBlock(file, pos, bytes, count)
        override fun flush() = Unit
        override fun close() = Unit
    }

    override fun close() {
        client.dispatcher.cancelAll()
        client.connectionPool.evictAll()
    }
}
