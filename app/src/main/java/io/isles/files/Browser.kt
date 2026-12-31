package io.isles.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import kotlinx.coroutines.launch

@Composable
fun Browser(vm: BrowserModel, open: (File) -> Unit) {
    LiveMonitor()
    if (vm.meshSettings) {
        MeshScreen(vm)
        return
    }
    if (vm.syncing) {
        SyncScreen(vm)
        return
    }
    vm.gallery?.let { photos ->
        GalleryScreen(photos, vm.meshPreviews, { vm.gallery = null }) { item ->
            vm.gallery = null
            if (photos.volume == null) open(item.file) else vm.cacheAndOpen(photos.volume, item)
        }
        return
    }
    val playback = vm.playback
    if (playback != null) {
        VideoScreen(playback, vm.profile(playback.volume)?.login?.serverHost(), { vm.playback = null }) {
            vm.playback = null
            vm.cacheAndOpen(playback.volume, playback.entry)
        }
        return
    }
    val host = remember { SnackbarHostState() }
    LaunchedEffect(vm.previews) { for (file in vm.previews) open(file) }
    LaunchedEffect(vm) {
        for (message in vm.notices) {
            host.currentSnackbarData?.dismiss()
            launch { host.showSnackbar(message, duration = SnackbarDuration.Short) }
        }
    }
    if (vm.recent) {
        RecentScreen(vm, open, host)
        BrowserDialogs(vm)
        return
    }
    val scope = rememberCoroutineScope()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    var add by remember { mutableStateOf(false) }
    ModalNavigationDrawer(
        drawerState = drawer, gesturesEnabled = drawer.isOpen,
        drawerContent = { Places(vm, { vm.recent = true }, { smb ->
            scope.launch { drawer.close() }
            vm.reconnect(smb)
        }, { kind, volume ->
            scope.launch { drawer.close() }
            vm.showLogin(kind, volume)
        }) { dir ->
            scope.launch { drawer.close() }
            vm.navigate(dir)
        } }
    ) {
        val pane = vm.current
        val selecting = vm.selected.isNotEmpty()
        BackHandler(drawer.isOpen || selecting || pane.search != null || pane.dir != vm.root || vm.clip != null) {
            when {
                drawer.isOpen -> scope.launch { drawer.close() }
                selecting -> vm.selected = emptySet()
                pane.search != null -> vm.search(null)
                pane.dir == vm.base(pane.dir) && pane.dir != vm.root -> vm.navigate(vm.root)
                pane.dir != vm.root -> vm.navigate(pane.dir.parentFile ?: vm.root)
                else -> vm.clip = null
            }
        }
        Scaffold(
            modifier = Modifier.imePadding(),
            snackbarHost = { SnackbarHost(host) },
            floatingActionButton = {
                val volume = vm.remote(pane.dir)
                val smb = volume is SmbVolume && !volume.serverRoot(pane.dir)
                if (!selecting && pane.search == null && pane.error == null && (smb || volume == null)) {
                    Box {
                        FloatingActionButton({ if (smb) vm.dialog = Dialog.FOLDER else add = true },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary, shape = RoundedCornerShape(19.dp)) {
                            Icon(if (smb) Icons.Rounded.CreateNewFolder else Icons.Rounded.Add,
                                if (smb) "新建文件夹" else "新建", Modifier.size(30.dp))
                        }
                        if (volume == null) DropdownMenu(add, { add = false }) {
                            DropdownMenuItem({ Text("新建文件夹") }, { add = false; vm.dialog = Dialog.FOLDER },
                                leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) })
                            DropdownMenuItem({ Text("新建文件") }, { add = false; vm.dialog = Dialog.FILE },
                                leadingIcon = { Icon(Icons.Rounded.NoteAdd, null) })
                        }
                    }
                }
            },
            bottomBar = {
                if (selecting || vm.clip != null) Surface(shadowElevation = 8.dp) {
                    Box(Modifier.navigationBarsPadding()) {
                        if (selecting) SelectionBar(vm) else PasteBar(vm)
                    }
                }
            }
        ) { insets ->
            Column(Modifier.fillMaxSize().padding(insets)) {
                Toolbar(vm) { scope.launch { drawer.open() } }
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 680.dp
                    val pager = rememberPagerState(initialPage = vm.active) { 2 }
                    LaunchedEffect(wide) {
                        if (!wide) {
                            pager.scrollToPage(vm.active)
                            snapshotFlow { pager.settledPage }.collect { vm.activate(it) }
                        }
                    }
                    Column {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            vm.panes.forEachIndexed { i, page ->
                                val active = vm.active == i
                                val colors = MaterialTheme.colorScheme
                                Surface(
                                    onClick = {
                                        if (wide) vm.activate(i)
                                        else scope.launch { pager.animateScrollToPage(i) }
                                    },
                                    shape = RoundedCornerShape(15.dp),
                                    modifier = Modifier.weight(1f),
                                    color = if (active) colors.primary else colors.surface,
                                    contentColor = if (active) colors.onPrimary else colors.onSurfaceVariant
                                ) {
                                    Row(Modifier.padding(horizontal = 13.dp, vertical = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                                        Icon(if (i == 0) Icons.Rounded.ViewSidebar else Icons.Rounded.VerticalSplit,
                                            if (i == 0) "左面板" else "右面板", Modifier.size(19.dp))
                                        Text(vm.label(page.dir), Modifier.weight(1f), fontSize = 15.sp,
                                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (active) Box(Modifier.size(6.dp).background(colors.onPrimary, RoundedCornerShape(50)))
                                    }
                                }
                            }
                        }
                        if (wide) Row(Modifier.fillMaxSize()) {
                            for (i in 0..1) Box(Modifier.weight(1f)) { FilePane(vm, i, open) }
                        } else HorizontalPager(pager, Modifier.fillMaxSize(), beyondViewportPageCount = 1) {
                            FilePane(vm, it, open)
                        }
                    }
                }
            }
        }
        BrowserDialogs(vm)
    }
}

@Composable
fun Tool(icon: ImageVector, title: String, click: () -> Unit) {
    IconButton(click) { Icon(icon, title, Modifier.size(23.dp)) }
}

@Composable
private fun Toolbar(vm: BrowserModel, drawer: () -> Unit) {
    val p = vm.current
    val n = vm.selected.size
    Row(Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        when {
            n > 0 -> {
                Tool(Icons.Rounded.Close, "退出选择") { vm.selected = emptySet() }
                Text("已选 $n 项", Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                Tool(Icons.Rounded.FlipToBack, "反选") {
                    vm.selected = p.items.map { it.file }.toSet() - vm.selected
                }
                Tool(Icons.Rounded.SelectAll, "全选") { vm.selected = p.items.map { it.file }.toSet() }
            }
            p.search != null -> {
                val focus = remember { FocusRequester() }
                Tool(Icons.Rounded.ArrowBack, "退出搜索") { vm.search(null) }
                TextField(p.search.orEmpty(), vm::search, Modifier.weight(1f).focusRequester(focus),
                    singleLine = true, placeholder = { Text("搜索此处及子文件夹") },
                    colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.background,
                        unfocusedContainerColor = MaterialTheme.colorScheme.background))
                LaunchedEffect(p) { focus.requestFocus() }
                Tool(Icons.Rounded.Close, "清空") { vm.search("") }
            }
            else -> {
                Tool(Icons.Rounded.Menu, "位置与收藏", drawer)
                Text("双屿文件", Modifier.weight(1f).padding(start = 5.dp), fontSize = 21.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
                Tool(Icons.Rounded.Search, "搜索") { vm.search("") }
                Tool(if (vm.grid) Icons.Rounded.ViewList else Icons.Rounded.GridView, "切换布局", vm::layout)
                Tool(Icons.Rounded.Tune, "排序与显示") { vm.dialog = Dialog.DISPLAY }
            }
        }
    }
}

@Composable
internal fun RowScope.FileAction(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(icon, null, tint = if (label == "删除") MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        Text(label, fontSize = 12.sp)
    }
}

@Composable
private fun SelectionBar(vm: BrowserModel) {
    Row(Modifier.fillMaxWidth()) {
        FileAction(Icons.Rounded.ContentCopy, "复制") { vm.stage(false) }
        val editable = vm.editableSelection()
        if (editable) FileAction(Icons.Rounded.ContentCut, "剪切") { vm.stage(true) }
        if (editable && vm.selected.size == 1) FileAction(Icons.Rounded.Edit, "重命名") { vm.dialog = Dialog.RENAME }
        FileAction(Icons.Rounded.Info, "属性") { vm.dialog = Dialog.DETAILS }
        if (editable) FileAction(Icons.Rounded.DeleteOutline, "删除") { vm.dialog = Dialog.DELETE }
    }
}

@Composable
private fun PasteBar(vm: BrowserModel) {
    val data = vm.clip ?: return
    val restriction = vm.pasteRestriction(data)
    val targets = if (restriction == null && vm.work == null) vm.pasteTargets(data) else emptySet()
    val reading by rememberMeshReading(MeshStore.saved?.takeIf { targets.isNotEmpty() })
    val waiting = vm.directPaste && targets.isNotEmpty() && reading.status?.directToAll(targets) != true
    Column {
        if (targets.isNotEmpty()) MeshPasteStatus(vm,targets,reading)
        Row(Modifier.fillMaxWidth().padding(end = 14.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.Rounded.Close, "取消粘贴") { vm.clip = null }
            Column(Modifier.weight(1f)) {
                Text("${if (data.move) "待移动" else "待复制"} ${data.files.size} 项", fontWeight = FontWeight.SemiBold)
                Text(data.files.first().name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Button(vm::paste, enabled = !waiting && vm.work == null && restriction == null &&
                vm.current.error == null && !vm.current.loading) {
                Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(restriction ?: if (waiting) "等待直连" else "粘贴到此处")
            }
        }
    }
}

@Composable
private fun Places(vm: BrowserModel, recent: () -> Unit, reconnect: (SmbVolume) -> Unit,
                   connect: (Protocol, NetworkVolume?) -> Unit, navigate: (File) -> Unit) {
    val settings by MeshStore.changes.collectAsState()
    val vpn by MeshNetwork.vpn.collectAsState()
    val mesh = settings?.takeIf { it.enabled }
    var forget by remember { mutableStateOf<NetworkVolume?>(null) }
    forget?.let { v ->
        val profile = vm.profile(v)
        AlertDialog({ forget = null }, title = { Text("从侧栏移除连接？") },
            text = { Text(v.title + "\n\n" + (if (profile?.id != null) "将删除这条浏览连接的本机登录信息。" else "") +
                (if (profile?.tasks?.isNotEmpty() == true) "同时隐藏对应的同步快捷入口。" else "") +
                "同步任务及其登录信息和服务器文件会保留。") },
            confirmButton = { TextButton({ forget = null; vm.forgetConnection(v) }) {
                Text("移除", color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton({ forget = null }) { Text("取消") } })
    }
    @Composable fun place(dir: File, name: String, icon: ImageVector, saved: Boolean = false) {
        NavigationDrawerItem(label = { Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            selected = dir == vm.current.dir, icon = { Icon(icon, null) },
            onClick = { navigate(dir) },
            badge = if (saved) ({ Tool(Icons.Rounded.Star, "取消收藏") { vm.favorite(dir) } }) else null)
    }
    ModalDrawerSheet(drawerContainerColor = MaterialTheme.colorScheme.surface) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text("存储空间", Modifier.padding(12.dp), fontSize = 23.sp, fontWeight = FontWeight.Bold)
            Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.primaryContainer,
                onClick = { navigate(vm.root) }) {
                Column(Modifier.fillMaxWidth().padding(18.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PhoneAndroid, null)
                        Text("内部存储", Modifier.padding(start = 10.dp), fontWeight = FontWeight.Bold)
                    }
                    LinearProgressIndicator(progress = { if (vm.total == 0L) 0f else 1f - vm.free.toFloat() / vm.total },
                        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp))
                    Text("可用 ${bytes(vm.free)}  /  共 ${bytes(vm.total)}", fontSize = 13.sp)
                }
            }
            Spacer(Modifier.height(16.dp))
            NavigationDrawerItem(label = { Text("最近文件") }, selected = false,
                icon = { Icon(Icons.Rounded.History, null) }, onClick = recent)
            NavigationDrawerItem(label = { Text("文件同步") }, selected = false,
                icon = { Icon(Icons.Rounded.Sync, null) }, onClick = { vm.syncing = true })
            NavigationDrawerItem(label = { Text("异地组网") }, selected = false,
                icon = { Icon(Icons.Rounded.Hub, null) }, onClick = { vm.meshSettings = true },
                badge = { Text(when {
                    settings == null -> "EasyTier"
                    mesh == null -> "已暂停"
                    mesh.nativeVpn -> "高性能"
                    mesh.vpnProblem(vpn) != null -> if (mesh.embedded) "已避让" else "等待 VPN"
                    else -> mesh.modeTitle
                }) })
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("网络连接", Modifier.weight(1f).padding(horizontal = 12.dp), fontWeight = FontWeight.Bold)
                if (vm.hiddenTaskShortcuts) TextButton(vm::restoreTaskShortcuts, enabled = !vm.managingConnections) {
                    Text("恢复同步入口")
                }
            }
            if (vm.managingConnections) LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
            vm.libraryError?.let { error ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(error, Modifier.weight(1f), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(vm::restoreConnections, enabled = !vm.managingConnections) { Text("重试") }
                }
            }
            vm.volumes.forEach { v -> key(v) {
                val profile = requireNotNull(vm.profile(v))
                val login = profile.login
                val virtual = mesh?.targets?.get(login.serverHost())
                val status = when {
                    virtual != null && mesh.vpnProblem(vpn,virtual) != null -> "检查组网 · $virtual"
                    virtual != null && !mesh.embedded -> mesh.modeTitle + " · " + virtual
                    virtual != null -> "EasyTier · $virtual"
                    profile.id != null -> "已保存"
                    profile.tasks.isNotEmpty() -> "来自同步任务"
                    else -> "仅本次"
                }
                var menu by remember { mutableStateOf(false) }
                NavigationDrawerItem(label = {
                    Column {
                        Text("${login.protocol.title} · ${login.address.removePrefix("smb://")}",
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val route = if (mesh != null && virtual == null) "未走组网 · " else ""
                        Text("$route$status · ${login.user.ifBlank { "匿名" }}", maxLines = 1,
                            overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    }
                }, selected = v.owns(vm.current.dir), icon = { Icon(Icons.Rounded.Dns, null) },
                    onClick = { navigate(v.root) }, badge = {
                        Box {
                            IconButton({ menu = true }, enabled = !vm.managingConnections && vm.work == null) {
                                Icon(Icons.Rounded.MoreVert, "管理${v.title}")
                            }
                            DropdownMenu(menu, { menu = false }) {
                                if (v is SmbVolume) DropdownMenuItem(text = { Text("重新连接") },
                                    onClick = { menu = false; reconnect(v) })
                                if (profile.id == null) DropdownMenuItem(text = { Text("保存此连接") },
                                    onClick = { menu = false; vm.saveConnection(v) })
                                DropdownMenuItem(text = { Text("重新登录") },
                                    onClick = { menu = false; connect(v.protocol, v) })
                                DropdownMenuItem(text = { Text("断开连接") },
                                    onClick = { menu = false; vm.disconnect(v) })
                                if (profile.retained) DropdownMenuItem(
                                    text = { Text("从侧栏移除", color = MaterialTheme.colorScheme.error) },
                                    onClick = { menu = false; forget = v })
                            }
                        }
                    })
            } }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Protocol.entries.forEach { kind ->
                    OutlinedButton({ connect(kind, null) }, Modifier.weight(1f), enabled = !vm.managingConnections,
                        contentPadding = PaddingValues(6.dp)) {
                        Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                        Text(kind.title)
                    }
                }
            }
            HorizontalDivider(Modifier.padding(vertical = 10.dp))
            place(vm.downloads, "下载", Icons.Rounded.Download)
            place(File(vm.root, "DCIM"), "相机", Icons.Rounded.PhotoCamera)
            place(File(vm.root, "Pictures"), "图片", Icons.Rounded.Image)
            place(File(vm.root, "Documents"), "文档", Icons.Rounded.Description)
            place(File(vm.root, "Movies"), "视频", Icons.Rounded.Movie)
            place(File(vm.root, "Music"), "音乐", Icons.Rounded.MusicNote)
            HorizontalDivider(Modifier.padding(vertical = 12.dp))
            Text("收藏夹", Modifier.padding(12.dp), fontWeight = FontWeight.Bold)
            if (vm.favorites.isEmpty()) Text("点击路径旁的星标收藏当前文件夹", Modifier.padding(12.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            vm.favorites.forEach { path -> place(File(path), vm.label(File(path)), Icons.Rounded.Folder, true) }
        }
    }
}
