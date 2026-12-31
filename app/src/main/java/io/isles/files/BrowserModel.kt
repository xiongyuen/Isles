package io.isles.files

import android.app.Application
import android.os.Environment
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.util.concurrent.CopyOnWriteArrayList

class Pane(initial: File) {
    var dir by mutableStateOf(initial)
    var items by mutableStateOf(emptyList<Entry>())
    var error by mutableStateOf<String?>(null)
    var loading by mutableStateOf(false)
    var search by mutableStateOf<String?>(null)
    var progress by mutableStateOf<SearchStatus?>(null)
    var job: Job? = null
    var cache: Pair<File, List<Entry>>? = null
    val scroll = mutableMapOf<File, Pair<Int, Int>>()
}

data class Clip(val files: List<File>, val move: Boolean, val entries: Map<File, Entry>, val recent: Boolean = false)
internal data class Work(val title: String, val name: String, val index: Int, val count: Int, val canStop: Boolean,
                         val progress: CopyProgress? = null)
enum class Dialog { FILE, FOLDER, RENAME, DELETE, DETAILS, DISPLAY, ISSUES, CONNECT }

private fun Exception.reason() = when (this) {
    is java.net.UnknownHostException -> "找不到服务器，请检查地址和网络"
    is java.net.SocketTimeoutException -> "连接超时，请检查局域网和端口"
    is java.net.ConnectException -> "无法连接，请检查服务是否开启及端口是否正确"
    is javax.net.ssl.SSLException -> "TLS 连接失败，请检查服务器证书和主机名"
    is java.net.URISyntaxException -> "地址格式无效"
    is AccessDeniedException, is SecurityException -> "没有访问权限"
    is NoSuchFileException -> "项目已不存在"
    else -> message ?: "操作失败"
}

class BrowserModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("browser", 0)
    private val storage = LocalFiles(Environment.getExternalStorageDirectory())
    val root = storage.root
    val downloads = File(root, Environment.DIRECTORY_DOWNLOADS)
    val panes = List(2) { index ->
        val default = if (index == 0) root else downloads
        Pane(File(prefs.getString("path$index", null) ?: default.path))
    }
    var active by mutableIntStateOf(0)
        private set
    val current get() = panes[active]
    private var selection = emptyMap<File, Entry>()
    private var paths by mutableStateOf(emptySet<File>())
    var selected: Set<File>
        get() = paths
        set(value) {
            val retained = selection.filterKeys { it in value }
            selection = if (retained.size == value.size) retained else
                retained + current.items.filter { it.file in value && it.file !in retained }.associateBy { it.file }
            paths = value
        }
    var clip by mutableStateOf<Clip?>(null)
    var dialog by mutableStateOf<Dialog?>(null)
    internal var work by mutableStateOf<Work?>(null)
        private set
    var issues by mutableStateOf("")
    private var worker: Job? = null
    val notices = Channel<String>(Channel.UNLIMITED)
    var favorites by mutableStateOf(prefs.getStringSet("favorites", emptySet()).orEmpty().toSet())
        private set
    var grid by mutableStateOf(prefs.getBoolean("grid", false))
        private set
    var directPaste by mutableStateOf(prefs.getBoolean("directPaste", false))
        private set
    var meshPreviews by mutableStateOf(prefs.getBoolean("meshPreviews", true))
        private set

    fun toggleMeshPreviews() {
        meshPreviews = !meshPreviews
        prefs.edit().putBoolean("meshPreviews",meshPreviews).apply()
    }

    fun preferDirectPaste(enabled: Boolean) {
        directPaste = enabled
        prefs.edit().putBoolean("directPaste", enabled).apply()
    }
    var hidden by mutableStateOf(prefs.getBoolean("hidden", false))
        private set
    var order by mutableStateOf(Order.valueOf(prefs.getString("order", null) ?: "NAME"))
        private set
    var descending by mutableStateOf(prefs.getBoolean("descending", false))
        private set
    var free by mutableLongStateOf(0L)
    var total by mutableLongStateOf(0L)

    val volumes = mutableStateListOf<NetworkVolume>()
    private val sessions = CopyOnWriteArrayList<NetworkVolume>()
    private val accounts = mutableStateMapOf<NetworkVolume, ConnectionProfile>()
    private val connections = ConnectionBook(app.noBackupFilesDir)
    private val taskStore = SyncStore(app)
    var managingConnections by mutableStateOf(false)
        private set
    var libraryError by mutableStateOf<String?>(null)
        private set
    var hiddenTaskShortcuts by mutableStateOf(false)
        private set
    internal fun profile(volume: NetworkVolume) = accounts[volume]
    fun account(volume: NetworkVolume) = requireNotNull(accounts[volume]) { "连接已断开，请重新连接" }.login
    var syncing by mutableStateOf(false)
    var meshSettings by mutableStateOf(false)
    fun remote(file: File) = sessions.firstOrNull { it.owns(file) }
    fun base(file: File) = remote(file)?.root ?: root
    fun label(file: File) = if (file == root) "内部存储" else
        volumes.firstOrNull { it.root == file }?.title ?: file.name
    var protocol by mutableStateOf(Protocol.SMB)
    var loginAddress by mutableStateOf("")
    var loginUser by mutableStateOf("")
    var connectionError by mutableStateOf<String?>(null)
    var connecting by mutableStateOf(false)
    private var connectingJob: Job? = null
    val previews = Channel<File>(Channel.UNLIMITED)
    var playback by mutableStateOf<Playback?>(null)
    internal var gallery by mutableStateOf<Gallery?>(null)
    var recent by mutableStateOf(false)
    var recentRevision by mutableIntStateOf(0)
        private set
    private val history = RecentFiles(app, root)
    suspend fun recentFiles(opened: Boolean) = withContext(Dispatchers.IO) { history.list(opened, hidden) }
    fun clearRecent() = history.clear()
    private val previewDir = File(app.cacheDir, "preview")
    init {
        restoreConnections()
        viewModelScope.launch(Dispatchers.IO) {
            clearStalePictures(app)
            val expiry = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
            previewDir.listFiles()?.filter { it.name.startsWith("open-") && it.lastModified() < expiry }
                ?.forEach { it.deleteRecursively() }
        }
    }

    private fun attach(v: NetworkVolume, profile: ConnectionProfile) {
        accounts[v] = profile
        sessions.add(v)
        volumes.add(v)
    }

    fun restoreConnections() = loadConnections(false)
    fun restoreTaskShortcuts() = loadConnections(true)

    private fun loadConnections(showHidden: Boolean) {
        if (connecting || managingConnections) return
        managingConnections = true
        libraryError = null
        viewModelScope.launch {
            try {
                val existing = accounts.values.sortedBy { it.retained }.associateBy { it.identity }
                val (list, additions) = withContext(Dispatchers.IO) {
                    if (showHidden) connections.showTaskShortcuts()
                    val list = connections.load(taskStore.plans())
                    // Constructors are local only. Do not list a server until the user chooses it.
                    list to list.profiles.filter { existing[it.identity]?.login?.password != it.login.password }.map { profile ->
                        profile to runCatching { profile.login.connect() }.getOrNull()
                    }
                }
                hiddenTaskShortcuts = list.hiddenTasks
                val restored = list.profiles.associateBy { it.identity }
                for (v in volumes.toList()) {
                    val old = accounts.getValue(v)
                    if (existing[old.identity] !== old) continue
                    val incoming = restored[old.identity]
                    if (incoming != null && old.login.password == incoming.login.password) {
                        accounts[v] = incoming
                    } else if (old.retained && (incoming != null || list.failures == 0)) {
                        detach(v)
                    }
                }
                for ((profile, v) in additions) if (v != null) attach(v, profile)
                if (list.failures > 0 || additions.any { it.second == null })
                    libraryError = "部分登录信息无法读取，请重试或重新登录。"
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { libraryError = "无法读取已保存的连接，请重试。" }
            finally { managingConnections = false }
        }
    }

    fun showLogin(kind: Protocol, volume: NetworkVolume? = null) {
        protocol = kind
        loginAddress = volume?.let { accounts[it]?.login?.address }.orEmpty()
        loginUser = volume?.let { accounts[it]?.login?.user }.orEmpty()
        connectionError = null
        dialog = Dialog.CONNECT
    }

    fun connect(address: String, user: String, password: String, remember: Boolean) {
        if (connecting || managingConnections) return
        val login = Login(protocol, address, user, password)
        connecting = true
        connectionError = null
        connectingJob = viewModelScope.launch {
            var pending: NetworkVolume? = null
            try {
                val (volume, entries) = withContext(Dispatchers.IO) {
                    val v = login.connect()
                    pending = v
                    v to v.list(v.root)
                }
                val identity = login.identity()
                val previous = volumes.filter { accounts[it]?.identity == identity }
                val old = previous.mapNotNull { accounts[it] }.firstOrNull { it.retained }
                var profile = ConnectionProfile(login)
                if (remember) {
                    val updated = profile.copy(id = old?.id, tasks = old?.tasks.orEmpty())
                    profile = withContext(Dispatchers.IO) {
                        try { connections.save(updated) }
                        catch (e: Exception) {
                            throw IOException("登录成功，但无法加密保存。请重试，或取消勾选保存后临时连接。", e)
                        }
                    }
                }
                // A one-off login may not overwrite a saved account.
                previous.filter { remember || accounts[it]?.retained == false }.forEach(::detach)
                attach(volume, profile)
                pending = null
                dialog = null
                current.cache = volume.root to entries
                navigate(volume.root, reuse = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                connectionError = e.reason().take(220)
            } catch (e: LinkageError) {
                connectionError = "当前设备不支持该协议组件（${e.javaClass.simpleName}）"
            } finally {
                connecting = false
                pending?.let { v -> withContext(NonCancellable + Dispatchers.IO) { runCatching { v.close() } } }
            }
        }
    }

    fun dismissConnection() {
        connectingJob?.cancel()
        dialog = null
        connectionError = null
    }

    private fun manage(v: NetworkVolume, action: suspend (ConnectionProfile) -> Unit) {
        val profile = accounts[v] ?: return
        if (managingConnections || connecting || work != null) return
        managingConnections = true
        viewModelScope.launch {
            try { action(profile) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { libraryError = "连接信息未能更新，请重试。" }
            finally { managingConnections = false }
        }
    }

    fun saveConnection(v: NetworkVolume) = manage(v) { profile ->
        val other = volumes.firstOrNull { it != v && accounts[it]?.identity == profile.identity }
        val existing = other?.let { accounts[it] }
        val updated = profile.copy(id = existing?.id ?: profile.id, tasks = profile.tasks + existing?.tasks.orEmpty())
        val saved = withContext(Dispatchers.IO) { connections.save(updated) }
        if (other != null) detach(other)
        accounts[v] = saved
    }

    fun forgetConnection(v: NetworkVolume) = manage(v) { profile ->
        withContext(Dispatchers.IO) { connections.forget(profile) }
        if (profile.tasks.isNotEmpty()) hiddenTaskShortcuts = true
        detach(v)
    }

    fun disconnect(v: NetworkVolume) = manage(v) { profile ->
        val idle = if (profile.retained) withContext(Dispatchers.IO) { profile.login.connect() } else null
        detach(v)
        if (idle != null) {
            attach(idle, profile)
            notices.trySend("已断开，点服务器可再次连接")
        }
    }

    private fun detach(v: NetworkVolume) {
        if (clip?.files?.any { v.owns(it) } == true) clip = null
        panes.filter { v.owns(it.dir) }.forEach {
            if (it == current) selected = emptySet()
            it.dir = root
            it.items = emptyList()
            it.search = null
            it.scroll.clear()
            load(it)
        }
        sessions.remove(v)
        accounts.remove(v)
        volumes.remove(v)
        viewModelScope.launch(Dispatchers.IO) { runCatching { v.close() } }
    }

    override fun onCleared() {
        val snapshot = sessions.toList()
        Thread { snapshot.forEach { runCatching { it.close() } } }.start()
    }

    fun open(entry: Entry, localOpen: (File) -> Unit, siblings: List<Entry> = current.items) {
        val file = entry.file
        val volume = remote(file)
        if (entry.isPhoto()) {
            if (volume == null) history.remember(file)
            gallery = Gallery(entry, siblings, volume, acrossFolders = recent || !current.search.isNullOrBlank())
            return
        }
        if (volume == null) {
            history.remember(file)
            return localOpen(file)
        }
        if (isVideo(file)) {
            val siblings = current.cache?.takeIf { it.first == file.parentFile }?.second ?: current.items
            playback = Playback(volume, entry, siblings)
            return
        }
        cacheAndOpen(volume, entry)
    }

    fun cacheAndOpen(volume: NetworkVolume, entry: Entry) {
        val file = entry.file
        run("缓存", listOf(file), canStop = true) { _, check ->
            previews.trySend(volume.cacheForOpen(entry, previewDir, check))
        }
    }

    fun activate(index: Int) {
        if (index != active) {
            selected = emptySet()
            active = index
        }
    }

    fun toggle(file: File) {
        selected = if (file in selected) selected - file else selected + file
    }

    fun favorite(dir: File) {
        favorites = if (dir.path in favorites) favorites - dir.path else favorites + dir.path
        prefs.edit().putStringSet("favorites", favorites).apply()
    }

    fun layout() {
        grid = !grid
        prefs.edit().putBoolean("grid", grid).apply()
    }

    fun sort(by: Order = order, reverse: Boolean = descending, showHidden: Boolean = hidden) {
        order = by
        descending = reverse
        hidden = showHidden
        selected = emptySet()
        prefs.edit().putString("order", order.name).putBoolean("descending", descending)
            .putBoolean("hidden", hidden).apply()
        panes.forEach { it.scroll.clear(); load(it, useCache = true) }
    }

    fun navigate(dir: File, reuse: Boolean = false) {
        if (!dir.toPath().startsWith(root.toPath()) && remote(dir) == null) return
        selected = emptySet()
        current.search = null
        current.dir = dir
        current.items = emptyList()
        if (remote(dir) == null) prefs.edit().putString("path$active", dir.path).apply()
        load(current, useCache = reuse)
    }

    fun search(query: String?) {
        selected = emptySet()
        current.items = emptyList()
        current.search = query
        load(current, query != null, useCache = true)
    }

    fun refresh() {
        panes.forEach { load(it) }
        viewModelScope.launch {
            val space = withContext(Dispatchers.IO) { root.usableSpace to root.totalSpace }
            free = space.first
            total = space.second
        }
    }

    fun refreshFolder(index: Int) {
        val p = panes[index]
        val smb = remote(p.dir) as? SmbVolume
        if (smb != null) load(p, reconnect = p.error != null, refreshShares = true)
        else refresh()
    }

    internal fun meshChanged(before: MeshConfig?, after: MeshConfig?) {
        for (p in panes) {
            val v = remote(p.dir) ?: continue
            val host = profile(v)?.login?.serverHost() ?: continue
            if (before?.targets?.containsKey(host) != true && after?.targets?.containsKey(host) != true) continue
            p.job?.cancel()
            p.cache = null
            p.items = emptyList()
            p.progress = null
            p.loading = false
            if (p == current) selected = emptySet()
            // Never submit credentials to a LAN address just because the user paused.
            if (after?.enabled == true && host in after.targets && p == current && p.search.isNullOrEmpty())
                load(p,refreshShares = true)
            else p.error = "组网方式已切换，请确认网络后刷新目录"
        }
    }

    fun reconnect(smb: SmbVolume) {
        if (smb !in volumes || work != null) return
        val pane = current
        if (!smb.owns(pane.dir)) {
            pane.dir = panes.firstOrNull { smb.owns(it.dir) }?.dir ?: smb.root
            pane.search = null
            pane.items = emptyList()
        }
        selected = emptySet()
        load(pane, reconnect = true)
    }

    private fun load(p: Pane, debounce: Boolean = false, useCache: Boolean = false, reconnect: Boolean = false,
                     refreshShares: Boolean = false) {
        p.job?.cancel()
        val dir = p.dir
        val q = p.search.orEmpty().trim()
        val volume = remote(dir)
        val by = order
        val reverse = descending
        val show = hidden
        val cached = p.cache?.takeIf { useCache && it.first == dir }?.second
        if (cached == null) p.cache = null
        p.loading = true
        p.progress = null
        p.error = null
        p.job = viewModelScope.launch {
            try {
                if (debounce && q.isNotEmpty()) delay(320)
                val (items, visible) = withContext(Dispatchers.IO) {
                    fun read(folder: File) = volume?.list(folder) ?: storage.list(folder)
                    val entries = cached ?: if (volume is SmbVolume)
                        volume.listDirectory(dir, refresh = reconnect || refreshShares, reconnect = reconnect,
                            browsing = true) else read(dir)
                    ensureActive()
                    val results = if (q.isEmpty()) entries else searchTree(dir, q, show,
                        { if (it == dir) entries else read(it) }, { ensureActive() }) { status, found ->
                        withContext(Dispatchers.Main) {
                            p.progress = status
                            if (found.size != p.items.size) p.items = found.toList()
                        }
                    }
                    entries to arrange(results, by, reverse, show, "")
                }
                p.cache = dir to items
                p.items = visible
                if (reconnect && volume is SmbVolume) notices.trySend("SMB 已重新连接")
                if (p == current && selected.isNotEmpty()) selected = selected.intersect(p.items.map { it.file }.toSet())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                p.items = emptyList()
                p.error = e.reason()
            } catch (e: LinkageError) {
                p.items = emptyList()
                p.error = "当前设备不支持该协议组件"
            }
            p.loading = false
        }
    }

    fun editableSelection(): Boolean = when (val volume = remote(current.dir)) {
        null -> true
        is SmbVolume -> selected.all(volume::editable)
        else -> false
    }

    internal fun selectedEntries() = selection

    fun stage(move: Boolean) {
        if (selected.isEmpty() || (move && !editableSelection())) return
        clip = Clip(topLevelSelection(selected), move, selectedEntries())
        selected = emptySet()
        current.search?.let { search(null) }
    }

    fun stageRecent(entries: List<Entry>, move: Boolean) {
        if (entries.isEmpty()) return
        selected = emptySet()
        val snapshot = entries.associateBy { it.file }
        clip = Clip(snapshot.keys.toList(), move, snapshot, recent = true)
        if (move && remote(current.dir) != null) {
            val local = panes.indexOfFirst { remote(it.dir) == null }
            if (local >= 0) activate(local) else navigate(root)
        }
        if (current.search != null) search(null)
        recent = false
    }

    fun deleteRecent(entries: List<Entry>) {
        val snapshot = entries.associateBy { it.file }
        run("删除", snapshot.keys.toList()) { file, _ ->
            storage.deleteRecent(snapshot.getValue(file))
            history.relocate(file, null)
        }
    }

    fun pasteRestriction(data: Clip): String? {
        val dest = current.dir
        val dst = remote(dest)
        val src = remote(data.files.first())
        return when {
            dst is SmbVolume && dst.serverRoot(dest) -> "请先进入共享"
            dst is SmbVolume && src is SmbVolume && !data.files.all(src::editable) -> "请切到本机"
            dst is DavVolume && (data.move || src != null) -> "请切换目标"
            src is DavVolume && dst != null -> "请切到本机"
            else -> null
        }
    }

    internal fun pasteTargets(data: Clip): Set<String> {
        val mesh = MeshStore.saved?.takeIf { it.enabled } ?: return emptySet()
        // A normal clipboard originates from one volume. Recent files are local.
        fun login(file: File) = remote(file)?.let { profile(it)?.login }
        return mesh.transferTargets(login(data.files.first()),login(current.dir))
    }

    fun paste() {
        val data = clip ?: return
        if (pasteRestriction(data) != null) return
        val dest = current.dir
        val known = current.cache?.takeIf { it.first == dest }?.second?.map { it.name }?.toSet().orEmpty()
        val routes = mutableSetOf<CopyStep>()
        val required = if (directPaste) pasteTargets(data) else emptySet()
        run(if (data.move) "移动" else "复制", data.files, data, checkRoutes = required, detail = {
            routes.joinToString("、") { it.title }
        }) { file, check ->
            val entry = requireNotNull(data.entries[file]) { "项目已变化，请重新选择" }
            val src = remote(file)
            if (src == null) storage.verifySelection(entry)
            val dst = remote(dest)
            when {
                src == null && dst == null -> {
                    val target = storage.transfer(file, dest, data.move, checkpoint = check)
                    if (data.move) history.relocate(file, target)
                }
                (src is SmbVolume && dst is SmbVolume) ||
                    (src == null && dst is SmbVolume) ||
                    (data.move && src is SmbVolume && dst == null) -> {
                    require(file.name !in known) { "目标中已有同名项目，未覆盖" }
                    SmbOperations(storage, check).paste(entry, src as? SmbVolume, dest, dst as? SmbVolume, data.move,
                        published = { copy -> reuseThumbnail(entry, copy) }) { p ->
                        if (p.done == p.total && (p.step == CopyStep.SERVER || p.step == CopyStep.RELAY)) routes.add(p.step)
                        work = work?.copy(progress = p)
                    }
                    if (data.move && src == null) history.relocate(file, null)
                }
                data.move || (src != null && dst != null) -> error("此连接不支持这项操作")
                src != null -> src.download(entry, storage, dest, check)
                dst != null -> {
                    require(file.name !in known) { "已有同名项目，未上传" }
                    dst.send(file, storage, dest, check)
                }
            }
        }
    }

    internal data class DeletePlan(val local: List<LocalFiles.Mark> = emptyList(), val remote: List<Entry> = emptyList())

    internal suspend fun prepareDelete(files: List<File>, entries: Map<File,Entry>, smb: SmbVolume?) =
        withContext(Dispatchers.IO) {
            files.associateWith { file ->
                val item = entries.getValue(file)
                if (smb == null) DeletePlan(local = storage.snapshot(item))
                else DeletePlan(remote = SmbOperations(storage) { ensureActive() }.snapshot(item, smb))
            }
        }

    internal fun remove(files: List<File>, entries: Map<File,Entry>, smb: SmbVolume?,
                        frozen: Map<File,DeletePlan>) {
        if (!editableSelection() || smb !== remote(current.dir)) return
        run("删除",files) { file,check ->
            if (smb == null) storage.deleteSnapshot(frozen.getValue(file).local)
            else SmbOperations(storage,check).delete(smb,entries.getValue(file),frozen.getValue(file).remote)
        }
    }

    fun save(kind: Dialog, name: String) {
        val dir = current.dir
        val old = selected.singleOrNull()
        val original = selectedEntries()[old]
        val volume = remote(dir)
        if (volume is SmbVolume) {
            when (kind) {
                Dialog.FOLDER -> run("新建文件夹", listOf(File(dir, name))) { _, _ ->
                    volume.mkdir(volume.child(dir, name))
                }
                Dialog.RENAME -> {
                    val item = selectedEntries()[old] ?: return
                    if (name != item.name) run("重命名", listOf(item.file)) { file, _ ->
                        volume.move(item, volume.child(requireNotNull(file.parentFile), name))
                    }
                }
                else -> Unit
            }
            return
        }
        if (volume != null) return
        if (kind == Dialog.RENAME && old != null) {
            if (name != old.name && original != null) run("重命名", listOf(old)) { file, _ ->
                storage.verifySelection(original)
                storage.transfer(file, requireNotNull(file.parentFile), true, name)
            }
        } else if (kind == Dialog.FILE || kind == Dialog.FOLDER) {
            run("新建", listOf(File(dir, name))) { _, _ -> storage.create(dir, name, kind == Dialog.FOLDER) }
        }
    }

    fun cancel() { worker?.cancel() }

    private fun run(title: String, files: List<File>, data: Clip? = null, canStop: Boolean = data != null,
                    checkRoutes: Set<String> = emptySet(),
                    detail: () -> String = { "" },
                    action: (File, () -> Unit) -> Unit) {
        if (work != null || files.isEmpty()) return
        selected = emptySet()
        val remaining = files.toMutableSet()
        val failures = mutableListOf<String>()
        worker = viewModelScope.launch {
            try {
                if (checkRoutes.isNotEmpty()) {
                    work = Work(title,"正在确认 EasyTier 直连…",1,files.size,canStop)
                    try {
                        withContext(Dispatchers.IO) { checkDirectStart(checkRoutes) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures.add(e.reason())
                        return@launch
                    }
                }
                files.forEachIndexed { i, file ->
                    ensureActive()
                    work = Work(title, file.name, i + 1, files.size, canStop)
                    try {
                        withContext(Dispatchers.IO) {
                            action(file) { ensureActive() }
                            remaining.remove(file)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        failures.add("${file.name}：${e.reason()}")
                    } catch (e: LinkageError) {
                        failures.add("${file.name}：当前设备不支持该协议组件")
                    }
                }
            } finally {
                work = null
                if (data != null) clip = remaining.takeIf { it.isNotEmpty() }?.let { data.copy(files = it.toList()) }
                val done = files.size - remaining.size
                if (failures.isNotEmpty()) {
                    issues = "$title 已完成 $done / ${files.size} 项\n\n" + failures.take(6).joinToString("\n\n") +
                        if (failures.size > 6) "\n另有 ${failures.size - 6} 项失败" else ""
                    dialog = Dialog.ISSUES
                } else {
                    val note = detail().let { if (it.isEmpty()) "" else " · $it" }
                    notices.trySend(if (isActive) "${title}完成 · $done 项$note" else "已停止，完成 $done 项")
                }
                if (title != "缓存") {
                    recentRevision++
                    refresh()
                }
            }
        }
    }
}
