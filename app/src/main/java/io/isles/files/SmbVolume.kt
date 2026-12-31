package io.isles.files

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.*
import com.hierynomus.protocol.commons.socket.ProxySocketFactory
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.SMBTransportFactories
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

private fun smbName(value: String) = validSegment(value).also {
    require(it.none { c -> c in ":*?<>\"|" } && !it.endsWith('.') && !it.endsWith(' ')) { "SMB 路径含有不支持的字符" }
}

private fun Throwable.causes() = generateSequence(this) { it.cause }.take(12)
private fun Throwable.timedOut() = this is SocketTimeoutException || this is java.util.concurrent.TimeoutException

internal interface SmbCopySink : SyncSink {
    fun copyFrom(item: Entry, check: () -> Unit, progress: (Long) -> Unit): Boolean
}

// SMBJ 0.14 does not have a named NtStatus for STATUS_INVALID_DEVICE_REQUEST.
internal fun SMBApiException.copyUnsupported(): Boolean =
    failedCommand == SMB2MessageCommandCode.SMB2_IOCTL &&
        (statusCode == 0xC0000010L || status.name in setOf("STATUS_NOT_SUPPORTED", "STATUS_NOT_IMPLEMENTED",
            "STATUS_NOT_SAME_DEVICE", "STATUS_INVALID_PARAMETER"))

private val expiredStatuses = setOf(
    "STATUS_USER_SESSION_DELETED", "STATUS_NETWORK_SESSION_EXPIRED", "STATUS_NETWORK_NAME_DELETED",
    "STATUS_CONNECTION_DISCONNECTED", "STATUS_CONNECTION_RESET", "STATUS_IO_TIMEOUT",
    "STATUS_NETWORK_BUSY", "STATUS_FILE_CLOSED", "STATUS_INVALID_HANDLE"
)

internal fun Throwable.smbDisconnected(): Boolean {
    val chain = causes().toList()
    // Do not retry a denied login, a name collision or another file-level error.
    chain.filterIsInstance<SMBApiException>().firstOrNull()?.let { return it.status.name in expiredStatuses }
    return chain.any {
        it.timedOut() || it is SocketException || it is java.io.EOFException ||
            it is java.nio.channels.ClosedChannelException ||
            it is com.hierynomus.protocol.transport.TransportException ||
            (it is SMBRuntimeException && it.message.orEmpty().contains("already been closed", true))
    }
}

internal fun smbError(error: Exception, endpoint: String, listingShares: Boolean, listingFolder: Boolean = false): String {
    val chain = error.causes().toList()
    chain.filterIsInstance<MeshFailure>().firstOrNull()?.message?.let { return it }
    val status = chain.filterIsInstance<SMBApiException>().firstOrNull()?.status?.name
    return when {
        chain.any { it is UnknownHostException } -> "找不到服务器 $endpoint，请尝试局域网 IP 地址"
        chain.any { it.timedOut() } -> when {
            listingShares -> "已登录 $endpoint，读取共享列表超时。请刷新，或直接输入共享名。"
            listingFolder -> "读取 $endpoint 的文件夹超时，请重新连接后再试"
            else -> "连接 $endpoint 超时，请检查 Wi-Fi、端口和防火墙"
        }
        chain.any { it is NoRouteToHostException } -> "无法到达 $endpoint，请确认手机能访问该局域网"
        chain.any { it is ConnectException } -> "无法连接 $endpoint，请检查服务器是否开启 SMB 共享，以及手机能否访问此端口"
        status in setOf("STATUS_LOGON_FAILURE", "STATUS_WRONG_PASSWORD", "STATUS_ACCOUNT_DISABLED", "STATUS_ACCOUNT_LOCKED_OUT", "STATUS_PASSWORD_EXPIRED") ->
            "登录失败，请检查 SMB 用户名、密码或账号状态（$status）"
        status == "STATUS_BAD_NETWORK_NAME" -> "找不到这个共享，请仅输入服务器地址查看共享列表"
        listingShares -> "已登录，但无法列出共享。请确认账号可查看共享，或在地址后加 /共享名。"
        error.smbDisconnected() -> "与 $endpoint 的连接已中断，请检查网络后点“重新连接”"
        status == "STATUS_ACCESS_DENIED" -> "服务器拒绝操作，请检查账号的共享权限和文件夹权限"
        status == "STATUS_SHARING_VIOLATION" -> "文件正被其他程序占用，请关闭后重试"
        status == "STATUS_DIRECTORY_NOT_EMPTY" -> "目录仍有内容，未删除此文件夹"
        status == "STATUS_CANNOT_DELETE" -> "服务器不允许删除，请检查只读属性和删除权限"
        status in setOf("STATUS_OBJECT_NAME_NOT_FOUND", "STATUS_OBJECT_PATH_NOT_FOUND", "STATUS_NO_SUCH_FILE") ->
            "服务器上找不到此项目，请刷新后重试"
        status == "STATUS_DISK_FULL" -> "共享磁盘空间不足"
        status == "STATUS_OBJECT_NAME_COLLISION" -> "已有同名项目，未覆盖"
        status != null -> "SMB 操作失败（$status）"
        else -> "与 $endpoint 通信失败，请检查 SMB 2/3 服务（${chain.last().javaClass.simpleName}）"
    }
}

class SmbVolume(address: String, user: String, password: String, domain: String = "") : NetworkVolume(Protocol.SMB) {
    private val uri = URI(address.trim().replace('\\', '/').let {
        require(!it.contains("://") || it.startsWith("smb://", true)) { "请输入服务器地址，HTTP 地址请使用 WebDAV" }
        if (it.startsWith("smb://", true)) it else "smb://" + it.trimStart('/')
    }.replace(" ", "%20")).also {
        require(it.scheme.equals("smb", true) && it.host != null && it.userInfo == null && it.query == null &&
            it.fragment == null && (it.port == -1 || it.port in 1..65535)) {
            "请填写服务器 IP 或主机名，可选填端口或共享路径"
        }
    }
    private val prefix = uri.path.orEmpty().trim('/').let { path ->
        if (path.isEmpty()) emptyList() else path.split('/').map(::smbName)
    }
    private val port = if (uri.port == -1) 445 else uri.port
    private val endpoint = "${uri.host}:$port"
    override val title = "SMB · " + uri.rawAuthority + prefix.firstOrNull()?.let { "/$it" }.orEmpty()
    private val auth = if (user.isBlank()) AuthenticationContext.anonymous() else
        AuthenticationContext(user.substringAfter('\\'), password.toCharArray(), user.substringBefore('\\', domain))
    private val config = SmbConfig.builder()
        .withSecurityProvider(BCSecurityProvider())
        .withSocketFactory(object : ProxySocketFactory(10_000) {
            override fun createSocket(host: String, port: Int): Socket =
                FileSockets(host).createSocket(host, port).apply { keepAlive = true; tcpNoDelay = true }
        })
        .withTimeout(30, TimeUnit.SECONDS)
        // SMBJ's packet reader also waits when nothing is in flight. Limit requests
        // above, not the idle socket (otherwise a paused video dies after a minute).
        .withSoTimeout(0)
        .build()
    private var client: SMBClient? = null
    @Volatile private var session: Session? = null
    private val logins = MutableStateFlow(0)
    internal val sessionStarts = logins.asStateFlow()
    private var closed = false
    private var shareList: List<Entry>? = null
    private var shareRevision = -1L
    private val noServerCopy = java.util.concurrent.ConcurrentHashMap.newKeySet<DiskShare>()

    fun serverRoot(file: File) = prefix.isEmpty() && file == root
    private fun path(file: File) = prefix + segments(file).map(::smbName)
    internal fun relativePath(file: File) = path(file).drop(1).joinToString("\\")

    // Protect both the server's share list and a pinned share/subfolder used as a volume root.
    fun editable(file: File): Boolean = owns(file) && file != root && file.normalize() == file &&
        file.parentFile?.let { !serverRoot(it) } == true

    fun child(dir: File, name: String): File {
        require(!serverRoot(dir)) { "请先进入一个共享文件夹" }
        path(dir)
        require(name.length <= 255) { "名称过长" }
        return File(dir, smbName(name)).also { require(editable(it)) }
    }

    internal fun sameShare(file: File, dest: File) = owns(dest) && !serverRoot(dest) &&
        path(file).firstOrNull().equals(path(dest).firstOrNull(), ignoreCase = true)

    internal fun checkDestination(item: Entry, toVolume: SmbVolume, target: File) {
        if (!endpoint.equals(toVolume.endpoint, true)) return
        val from = path(item.file).joinToString("/")
        val to = toVolume.path(target).joinToString("/")
        require(!to.equals(from, true)) { "目标与原位置相同" }
        require(!item.folder || !to.startsWith("$from/", true)) { "不能放入文件夹自身或其子目录" }
    }

    @Synchronized private fun login(): Session {
        check(!closed) { "已断开连接" }
        session?.takeIf { it.connection.isConnected }?.let { return it }
        disconnectSession()
        // Each connection owns a fresh SMBJ pool. A stale pool cannot hand back
        // the previous socket after an IP change, suspend, or server restart.
        val next = SMBClient(config)
        try {
            val conn = next.connect(uri.host, port)
            val authenticated = try { conn.authenticate(auth) }
            catch (e: Exception) { runCatching { conn.close(true) }; throw e }
            client = next
            session = authenticated
            logins.value++
            return authenticated
        } catch (e: Exception) {
            runCatching { next.close() }
            throw e
        }
    }

    @Synchronized private fun disconnectSession(expected: Session? = session) {
        if (expected == null || session !== expected) return
        session = null
        noServerCopy.clear()
        runCatching { expected.connection.close(true) }
        runCatching { client?.close() }
        client = null
    }

    // One retry for idempotent reads only. A concurrent reader can already have
    // replaced the failed session, so invalidate only the connection we used.
    private inline fun <T> withSession(readOnly: Boolean = false, folder: Boolean = false, listingShares: Boolean = false,
                                       action: (Session) -> T): T {
        var retry = readOnly
        while (true) {
            val active = request { login() }
            try { return action(active) }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (e: IllegalArgumentException) { throw e }
            catch (e: Exception) {
                if (e.smbDisconnected()) {
                    disconnectSession(active)
                    if (retry && !Thread.currentThread().isInterrupted) {
                        retry = false
                        continue
                    }
                }
                throw IOException(smbError(e, endpoint, listingShares, folder), e)
            }
        }
    }

    private inline fun <T> request(block: () -> T): T {
        try { return block() }
        catch (e: java.util.concurrent.CancellationException) { throw e }
        catch (e: IllegalArgumentException) { throw e }
        catch (e: Exception) { throw IOException(smbError(e, endpoint, false), e) }
    }

    // Bind SRVSVC to the session used for browsing. Disconnect just the IPC$
    // tree after enumeration to release the pipe, leaving disk trees intact.
    @Synchronized private fun shares(refresh: Boolean): List<Entry> {
        check(!closed) { "已断开连接" }
        val revision = MeshNetwork.routeRevision(uri.host)
        if (!refresh && shareRevision == revision) shareList?.let { return it }
        val names = withSession(readOnly = true, listingShares = true) { connected ->
            connected.connectShare("IPC$").use {
                val service = ServerService(SMBTransportFactories.SRVSVC.getTransport(connected))
                service.shares1.asSequence()
                    .filter { (it.type and 0xffff) == 0 }
                    .map { it.netName }.filterNot { it.endsWith('$') }
                    .map(::smbName).distinct().toList()
            }
        }
        if (names.isEmpty()) throw IOException("已登录，未发现可见共享。请检查共享权限，或手动填写服务器/共享名")
        return names.map { Entry(File(root, it), true, 0, 0) }.also {
            shareList = it
            shareRevision = revision
        }
    }

    private fun disk(file: File, connected: Session): DiskShare {
        val name = path(file).firstOrNull() ?: throw IOException("请先打开一个共享文件夹")
        return connected.connectShare(name) as? DiskShare ?: throw IOException("此共享不是文件夹")
    }

    override fun list(dir: File) = listDirectory(dir)

    fun listDirectory(dir: File, refresh: Boolean = false, reconnect: Boolean = refresh,
                      browsing: Boolean = false): List<Entry> {
        if (reconnect) disconnectSession()
        if (serverRoot(dir)) return shares(refresh)
        return withSession(readOnly = true, folder = true) { active ->
            val share = disk(dir,active)
            val path = relativePath(dir)
            val rows = if (!browsing) share.list(path) else {
                // Same access as DiskShare.list. Send CLOSE in order but don't make
                // the UI wait another WAN round trip just to release a read handle.
                val folder = share.openDirectory(path,setOf(AccessMask.FILE_LIST_DIRECTORY,
                    AccessMask.FILE_READ_ATTRIBUTES,AccessMask.FILE_READ_EA),null,SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,null)
                try { folder.list() } finally { folder.closeNoWait() }
            }
            rows.mapNotNull { info ->
                val name = info.fileName
                if (name == "." || name == "..") return@mapNotNull null
                val folder = info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
                Entry(File(dir, validSegment(name)), folder, if (folder) 0L else info.endOfFile,
                    info.lastWriteTime.toEpochMillis(),
                    info.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L)
            }
        }
    }

    override fun read(file: File, output: OutputStream, check: () -> Unit) {
        val length = if (MeshNetwork.parallelRoute(uri.host) != null) syncStat(file)?.size else null
        transferReader(file,length ?: -1,0).use { input ->
            val buf = ByteArray(256 * 1024)
            var pos = 0L
            while (true) {
                check()
                val n = input.readAt(pos, buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) throw IOException("SMB 读取中断")
                output.write(buf, 0, n)
                pos += n
            }
        }
    }

    private class ReadHandle(val session: Session, val remote: com.hierynomus.smbj.share.File, val stamp: Stamp,
                             val index: Long)

    private fun openRead(file: File, active: Session): ReadHandle {
        val remote = disk(file, active).openFile(relativePath(file), setOf(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        try {
            val info = remote.fileInformation
            return ReadHandle(active, remote,
                Stamp(info.standardInformation.endOfFile, info.basicInformation.lastWriteTime.toEpochMillis()),
                info.internalInformation.indexNumber)
        } catch (e: Exception) { runCatching { remote.close() }; throw e }
    }

    override fun reader(file: File): RemoteReader =
        readerFor(file,withSession(readOnly = true) { openRead(file,it) })

    // The directory already supplied the size. Avoid a stat and a synchronous
    // close per tile. Positional reads all use this same open handle.
    internal fun photoReader(file: File): RemoteReader = withSession(readOnly = true) { active ->
        val remote = disk(file,active).openFile(relativePath(file), setOf(AccessMask.GENERIC_READ), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        object : RemoteReader {
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int) =
                remote.read(dest,pos,offset,count)
            override fun close() { remote.closeNoWait() }
        }
    }

    internal fun parallel(length: Long) = length >= 4L * 1024 * 1024 && MeshNetwork.parallelRoute(uri.host) != null

    // The same bounded window also works for sequential copies and sync.
    // These callers must finish closing file handles before a staging rename.
    internal fun transferReader(file: File, length: Long, start: Long): RemoteReader {
        if (!parallel(length - start)) return reader(file)
        val pool = SmbVideo(length,{ videoReader(file,length) {} })
        val range = pool.range(start)
        return object : RemoteReader by range {
            override fun close() { pool.closeAndWait() }
        }
    }

    internal fun videoReader(file: File, length: Long, listed: Entry? = null, report: (Int) -> Unit): RemoteReader {
        val first = withSession(readOnly = true) { openRead(file,it) }
        if (listed != null && (first.stamp.size != length ||
            listed.modified > 0 && first.stamp.modified != listed.modified)) {
            runCatching { first.remote.close() }
            throw IOException("视频已变化，请刷新目录后重新打开")
        }
        val primary = readerFor(file,first)
        val route = MeshNetwork.parallelRoute(uri.host)
        if (route == null || length < 4L * 1024 * 1024 || length != first.stamp.size) return primary
        fun current() = session === first.session && MeshNetwork.parallelRoute(uri.host) == route
        return ParallelVideoReader(primary,::current,report) { alive ->
            supplemental(first.session,alive) { authenticated,release ->
                val other = openRead(file,authenticated)
                check(alive() && other.stamp == first.stamp && other.index == first.index)
                object : RemoteReader {
                    override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int) =
                        other.remote.read(dest,pos,offset,count)
                    override fun close() = release()
                }
            }
        }
    }

    private fun <T> supplemental(original: Session, alive: () -> Boolean, open: (Session,() -> Unit) -> T): T {
        check(alive())
        val extra = SMBClient(config)
        try {
            val conn = extra.connect(uri.host,port)
            try {
                check(alive() && conn.connectionContext.serverGuid == original.connection.connectionContext.serverGuid)
                val authenticated = conn.authenticate(auth)
                check(alive())
                return open(authenticated) {
                    runCatching { conn.close(true) }
                    runCatching { extra.close() }
                }
            } catch (e: Exception) {
                runCatching { conn.close(true) }
                throw e
            }
        } catch (e: Exception) {
            runCatching { extra.close() }
            throw e
        }
    }

    private fun readerFor(file: File, first: ReadHandle): RemoteReader {
        val originalStamp = first.stamp
        return object : RemoteReader {
            private var handle = first
            private var released = false
            // Only handle replacement needs to be serialized. File.read uses
            // an explicit SMB offset and has no shared file position.
            @Synchronized private fun fileFor(active: Session): com.hierynomus.smbj.share.File {
                check(!released) { "读取已结束" }
                if (session !== active) throw SocketException("SMB 会话已更换")
                if (handle.session !== active) {
                    val next = openRead(file,active)
                    if (next.stamp != originalStamp || first.index != 0L && next.index != first.index) {
                        runCatching { next.remote.close() }
                        throw IllegalArgumentException("重连时发现远程文件已变化，请重新打开")
                    }
                    handle = next
                }
                return handle.remote
            }
            override fun readAt(pos: Long, dest: ByteArray, offset: Int, count: Int): Int {
                if (count == 0) return 0
                if (pos >= originalStamp.size) return -1
                return withSession(readOnly = true) { active ->
                    fileFor(active).read(dest, pos, offset, count)
                }
            }
            @Synchronized override fun close() {
                if (released) return
                released = true
                if (session === handle.session) {
                    try { handle.remote.close() }
                    catch (e: Exception) {
                        if (e.smbDisconnected()) disconnectSession(handle.session)
                        else throw IOException(smbError(e, endpoint, false), e)
                    }
                }
            }
        }
    }

    override fun upload(source: File, dest: File, check: () -> Unit) {
        require(editable(dest))
        val parent = requireNotNull(dest.parentFile)
        val part = File(parent, ".isles-upload-${java.util.UUID.randomUUID()}.part")
        val before = Stamp(source.length(), source.lastModified())
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        var created = false
        try {
            source.inputStream().use { input ->
                syncSink(part, 0, false).use { out ->
                    created = true
                    val buffer = ByteArray(256 * 1024)
                    var pos = 0L
                    while (true) {
                        check()
                        val n = input.read(buffer)
                        if (n < 0) break
                        hash.update(buffer, 0, n)
                        out.write(pos, buffer, n)
                        pos += n
                    }
                    out.flush()
                }
            }
            if (syncStat(part)?.size != before.size || SyncFolder(parent, this).digest(part, before.size, check) != hash.finishHash() ||
                Stamp(source.length(), source.lastModified()) != before) throw IOException("上传校验失败")
            check()
            syncMove(part, dest)
            created = false
        } finally {
            if (created) runCatching {
                syncStat(part)?.let { deleteOne(Entry(part, false, it.size, it.modified)) }
            }
        }
    }

    override fun mkdir(dir: File) {
        require(editable(dir)) { "请先进入共享目录" }
        val name = relativePath(dir)
        withSession { disk(dir, it).mkdir(name) }
    }

    // Check the opened object, then mutate that same handle. Never recurse via a link,
    // implicitly replace a destination, or replay a destructive request after a timeout.
    private fun modify(item: Entry, target: File?) {
        require(editable(item.file)) { "不能修改共享入口" }
        require(!item.reparse) { "不支持修改链接或重解析点" }
        val name = relativePath(item.file)
        val newName = target?.let {
            require(editable(it) && sameShare(item.file, it)) { "目标必须位于同一共享内" }
            checkDestination(item, this, it)
            relativePath(it)
        }
        val kind = if (item.folder) SMB2CreateOptions.FILE_DIRECTORY_FILE else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE
        withSession { active ->
            disk(item.file, active).open(name, setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN,
                setOf(kind, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)).use { handle ->
                val info = handle.fileInformation
                require(info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value == 0L) {
                    "不支持修改链接或重解析点"
                }
                require(info.standardInformation.isDirectory == item.folder && (item.folder ||
                    (info.standardInformation.endOfFile == item.size &&
                     info.basicInformation.lastWriteTime.toEpochMillis() == item.modified))) {
                    "原项目已变化，请刷新后重新选择"
                }
                if (newName == null) handle.deleteOnClose() else handle.rename(newName, false)
            }
        }
    }

    internal fun move(item: Entry, target: File) = modify(item, target)
    internal fun deleteOne(item: Entry) = modify(item, null)

    override fun syncStat(file: File): Stamp? = withSession(readOnly = true) { active ->
        val share = disk(file, active)
        val path = relativePath(file)
        try {
            val info = share.getFileInformation(path)
            require(!info.standardInformation.isDirectory) { "同名目录已存在" }
            Stamp(info.standardInformation.endOfFile, info.basicInformation.lastWriteTime.toEpochMillis())
        } catch (e: SMBApiException) {
            if (e.status.name in setOf("STATUS_NO_SUCH_FILE","STATUS_OBJECT_NAME_NOT_FOUND")) null else throw e
        }
    }

    override fun syncMove(from: File, to: File) = withSession { active ->
        require(from.parentFile == to.parentFile)
        disk(from, active).openFile(relativePath(from), setOf(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null,
            SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)).use {
            it.rename(relativePath(to), false)
        }
    }

    // Both handles must belong to the same tree connection. Open the unpublished
    // destination exclusively and reuse it for a relay if COPYCHUNK is unsupported.
    internal fun copySink(file: File): SyncSink = withSession { active ->
        require(editable(file))
        val share = disk(file, active)
        if (noServerCopy.contains(share)) return@withSession syncSink(file, 0, false)
        val out = share.openFile(relativePath(file), setOf(AccessMask.GENERIC_READ, AccessMask.GENERIC_WRITE),
            null, emptySet(), SMB2CreateDisposition.FILE_CREATE, setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        object : SmbCopySink, SyncSink by writer(out) {
            override fun copyFrom(item: Entry, check: () -> Unit, progress: (Long) -> Unit): Boolean = request {
                require(!item.folder && !item.reparse && item.size >= 0 && sameShare(item.file, file))
                val options = setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
                share.openFile(relativePath(item.file), setOf(AccessMask.GENERIC_READ), null,
                    setOf(SMB2ShareAccess.FILE_SHARE_READ), SMB2CreateDisposition.FILE_OPEN, options).use { input ->
                    val info = input.fileInformation
                    require(info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value == 0L &&
                        info.standardInformation.endOfFile == item.size &&
                        info.basicInformation.lastWriteTime.toEpochMillis() == item.modified) { "源文件已变化" }
                    var position = 0L
                    progress(0)
                    while (position < item.size) {
                        check()
                        val length = minOf(16L * 1024 * 1024, item.size - position)
                        try {
                            input.remoteCopyTo(position, out, position, length)
                        } catch (e: SMBApiException) {
                            // A failed write, timeout or lost reply is never replayed.
                            if (position != 0L || !e.copyUnsupported() ||
                                out.fileInformation.standardInformation.endOfFile != 0L) throw e
                            noServerCopy.add(share)
                            return@request false
                        }
                        position += length
                        progress(position)
                    }
                    true
                }
            }
        }
    }

    internal fun stagedSink(file: File, offset: Long, existing: Boolean, size: Long): SyncSink {
        val route = MeshNetwork.parallelRoute(uri.host)
        if (route == null || size < 4L * 1024 * 1024) return syncSink(file,offset,existing)
        require(path(file).any { it.startsWith(".isles-") && it.endsWith(".part") })
        val flags = setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,SMB2CreateOptions.FILE_OPEN_REPARSE_POINT)
        val access = setOf(AccessMask.GENERIC_WRITE,AccessMask.FILE_READ_ATTRIBUTES)
        val share = setOf(SMB2ShareAccess.FILE_SHARE_WRITE,SMB2ShareAccess.FILE_SHARE_READ)
        fun open(active: Session, create: Boolean) = disk(file,active).openFile(relativePath(file),
            access,null,share,if (create) SMB2CreateDisposition.FILE_CREATE else SMB2CreateDisposition.FILE_OPEN,flags)
        return withSession { active ->
            val main = open(active,!existing)
            try {
                val info = main.fileInformation
                require(info.standardInformation.endOfFile == offset && offset <= size &&
                    info.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value == 0L) {
                    "远端断点已变化"
                }
                fun valid() = session === active && MeshNetwork.parallelRoute(uri.host) == route
                ParallelSmbSink(writer(main),::valid) {
                    supplemental(active,::valid) { extra,release ->
                        val remote = open(extra,false)
                        val other = remote.fileInformation
                        check(valid() && other.internalInformation.indexNumber == info.internalInformation.indexNumber &&
                            other.basicInformation.fileAttributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value == 0L)
                        object : SyncSink by writer(remote) {
                            override fun close() { try { remote.close() } finally { release() } }
                        }
                    }
                }
            } catch (e: Exception) { runCatching { main.close() }; throw e }
        }
    }

    override fun syncSink(file: File, offset: Long, existing: Boolean): SyncSink = withSession { active ->
        val out = disk(file, active).openFile(relativePath(file),
            setOf(AccessMask.GENERIC_WRITE, AccessMask.FILE_READ_ATTRIBUTES), null, emptySet(),
            if (existing) SMB2CreateDisposition.FILE_OPEN else SMB2CreateDisposition.FILE_CREATE,
            setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE))
        try {
            require(out.fileInformation.standardInformation.endOfFile == offset) { "远端断点已变化" }
        } catch (e: Exception) { out.close(); throw e }
        writer(out)
    }

    private fun writer(out: com.hierynomus.smbj.share.File): SyncSink =
        object : SyncSink {
            override fun write(pos: Long, bytes: ByteArray, count: Int) = request {
                if (out.write(bytes, pos, 0, count) != count.toLong()) throw IOException("SMB 写入不完整")
            }
            override fun flush() = request { out.flush() }
            override fun close() = out.close()
        }

    @Synchronized override fun close() {
        closed = true
        disconnectSession()
        shareList = null
    }
}
