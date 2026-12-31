package io.isles.files

import android.Manifest
import android.os.Build
import android.os.FileObserver
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import java.io.File

@Suppress("DEPRECATION")
@Composable
fun LiveMonitor() {
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current.applicationContext
    LaunchedEffect(owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val store = SyncStore(context)
            val watchers = mutableMapOf<String,FileObserver>()
            try {
                var tick = 0
                while (isActive) {
                    val plans = store.plans().filter { it.timing == Timing.LIVE && !it.paused }
                    for (id in watchers.keys.toList()) if (plans.none { it.id == id }) watchers.remove(id)?.stopWatching()
                    plans.forEach { plan ->
                        if (plan.id !in watchers) {
                            val scope = this
                            val observer = object : FileObserver(plan.local, CLOSE_WRITE or MOVED_TO or CREATE) {
                                private var pending: Job? = null
                                override fun onEvent(event: Int, path: String?) {
                                    if (path == null || path.startsWith('.')) return
                                    pending?.cancel()
                                    pending = scope.launch {
                                        delay(3000)
                                        store.find(plan.id)?.takeIf { it.timing == Timing.LIVE }?.let {
                                            SyncSchedule.enqueue(context,it)
                                        }
                                    }
                                }
                            }
                            watchers[plan.id] = observer
                            observer.startWatching()
                        }
                        if (tick % 9 == 0) SyncSchedule.enqueue(context,plan)
                    }
                    tick++
                    delay(5000)
                }
            } finally { watchers.values.forEach { it.stopWatching() } }
        }
    }
}

@Composable
fun SyncScreen(vm: BrowserModel) {
    val context = LocalContext.current
    val store = remember { SyncStore(context.applicationContext) }
    var tasks by remember { mutableStateOf(store.plans()) }
    var editing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<SyncPlan?>(null) }
    var remove by remember { mutableStateOf<SyncPlan?>(null) }
    var history by remember { mutableStateOf<SyncPlan?>(null) }
    var bin by remember { mutableStateOf<SyncPlan?>(null) }
    var tick by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun notifyPermission() {
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    fun leave() {
        if (editing) editing = false else { vm.syncing = false; vm.restoreConnections(); vm.refresh() }
    }
    BackHandler { leave() }
    bin?.let { active ->
        TrashScreen(active) {
            bin = null
            tasks = store.plans()
        }
        return
    }
    if (editing) {
        Editor(vm, store, selected, { leave() }) { plan ->
            store.save(plan)
            SyncSchedule.configure(context, plan)
            store.update(plan.id, if (plan.paused) "已暂停" else "已保存")
            tasks = store.plans()
            editing = false
            if (plan.timing != Timing.MANUAL && !plan.paused) {
                notifyPermission()
                SyncSchedule.enqueue(context,plan)
            }
        }
        return
    }
    LaunchedEffect(Unit) { while (true) { delay(900); tick++ } }
    fun create() { selected = null; editing = true }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回") { leave() }
            Text("文件同步", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Tool(Icons.Rounded.Add, "创建同步任务") { create() }
        }
        if (tasks.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(18.dp), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Rounded.Sync, null, Modifier.size(66.dp), MaterialTheme.colorScheme.primary)
                Text("同步两个文件夹", Modifier.padding(vertical = 16.dp), fontSize = 21.sp, fontWeight = FontWeight.Bold)
                Text("在两个面板分别打开手机目录和网络目录，创建任务时会自动带入。也可以在创建页更换文件夹。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(24.dp))
                Button({ create() }) { Text("创建同步任务") }
            }
        } else LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(vertical = 12.dp)) {
            items(tasks, key = { it.id }) { plan ->
                val status = remember(tick, plan) { store.status(plan.id) }
                val fraction = remember(tick, plan) { store.progress(plan.id) }
                Surface(shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(plan.name, Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 18.sp)
                            Tool(Icons.Rounded.Edit, "编辑") { selected = plan; editing = true }
                            Tool(Icons.Rounded.DeleteOutline, "删除任务") { remove = plan }
                        }
                        Text(plan.mode.label + (if (plan.propagateDeletes) " · 同步删除" else "") + "  ·  " + if (plan.paused) "已暂停" else when(plan.timing) {
                            Timing.PERIODIC -> "每 ${plan.minutes} 分钟"
                            else -> plan.timing.label
                        }, color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                        Location(Icons.Rounded.PhoneAndroid, plan.local.removePrefix(vm.root.path).ifEmpty { "内部存储" })
                        Location(Icons.Rounded.Dns, plan.server.trimEnd('/') + "/" + plan.remote)
                        HorizontalDivider()
                        if (fraction >= 0f) LinearProgressIndicator({ fraction.coerceIn(0f,1f) }, Modifier.fillMaxWidth())
                        Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                        Row(Modifier.fillMaxWidth().clickable { bin = plan }.padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.RestoreFromTrash, null, Modifier.size(20.dp), MaterialTheme.colorScheme.primary)
                            Text("同步回收站",Modifier.padding(horizontal = 8.dp).weight(1f),color=MaterialTheme.colorScheme.primary)
                            Text(if (plan.trash.enabled) "${plan.trash.deletedDays} 天 · ${plan.trash.limit/GIB} GB" else "已关闭",
                                style = MaterialTheme.typography.bodySmall)
                            Icon(Icons.Rounded.ChevronRight, "打开回收站")
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button({
                                val active = plan.copy(paused = false)
                                if (plan.paused) { store.save(active); SyncSchedule.configure(context, active); tasks = store.plans() }
                                if (!plan.paused && SyncSchedule.running == plan.id) return@Button
                                store.update(plan.id,"已请求手动同步，等待核对断点…")
                                notifyPermission()
                                SyncSchedule.enqueue(context,active,manual = true)
                                tick++
                            }, contentPadding = PaddingValues(horizontal = 16.dp)) { Text(if (plan.paused) "继续同步" else "立即同步") }
                            if (!plan.paused) TextButton({
                                val paused = plan.copy(paused = true)
                                store.save(paused)
                                SyncSchedule.stop(context, plan.id)
                                store.update(plan.id,"已暂停 · 保留断点",log = true)
                                tasks = store.plans()
                            }) { Text("暂停") }
                            TextButton({ history = plan }) { Text("记录") }
                        }
                    }
                }
            }
            item { Text("暂停后保留断点，并暂停自动清理。点任务中的“同步回收站”可恢复文件、设置保留时间和容量。", Modifier.padding(10.dp),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
    history?.let { plan ->
        AlertDialog({ history = null }, title = { Text("同步记录") },
            text = { Text(store.history(plan.id).ifBlank { "暂无记录" },Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton({ history = null }) { Text("关闭") } })
    }
    remove?.let { plan ->
        AlertDialog({ remove = null }, title = { Text("删除「${plan.name}」？") },
            text = { Text("将停止同步并删除登录信息，保留两端文件和回收站副本。删除任务后会失去原路径和到期记录，建议先处理回收站。新任务不能沿用原断点。") },
            confirmButton = { TextButton({
                store.remove(plan.id)
                SyncSchedule.stop(context,plan.id)
                tasks = store.plans()
                remove = null
            }) { Text("删除任务") } }, dismissButton = {
                TextButton({ remove = null; bin = plan }) { Text("先看回收站") }
                TextButton({ remove = null }) { Text("取消") }
            })
    }
}

@Composable
private fun Location(icon: ImageVector, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, null, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Editor(vm: BrowserModel, store: SyncStore, old: SyncPlan?, back: () -> Unit, save: (SyncPlan) -> Unit) {
    var local by remember { mutableStateOf(vm.panes.firstOrNull { vm.remote(it.dir) == null }?.dir ?: vm.root) }
    var remote by remember { mutableStateOf(vm.panes.firstOrNull { vm.remote(it.dir) != null }?.dir) }
    var name by remember { mutableStateOf(old?.name.orEmpty()) }
    var mode by remember { mutableStateOf(old?.mode ?: Direction.ADD) }
    var propagateDeletes by remember { mutableStateOf(old?.propagateDeletes ?: false) }
    var trash by remember { mutableStateOf(old?.trash ?: TrashPolicy()) }
    var settings by remember { mutableStateOf(false) }
    var timing by remember { mutableStateOf(old?.timing ?: Timing.MANUAL) }
    var minutes by remember { mutableIntStateOf(old?.minutes ?: 60) }
    var wifi by remember { mutableStateOf(old?.wifi ?: true) }
    var charging by remember { mutableStateOf(old?.charging ?: false) }
    var picking by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val vol = remote?.let(vm::remote)
    val ready = old != null || (vol != null && !(vol is SmbVolume && vol.serverRoot(remote!!)))
    if (settings) TrashSettings(trash, { settings = false }) { trash = it; settings = false }
    if (picking != null) {
        val phone = picking == "phone"
        Picker(vm, if (phone) local else remote, phone, { picking = null }) {
            if (phone) local = it else remote = it
            picking = null
        }
        return
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack,"返回",back)
            Text(if (old == null) "新建同步任务" else "编辑任务", fontSize = 21.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name,{ name=it }, Modifier.fillMaxWidth(), singleLine=true, label={Text("任务名称")},
                placeholder={Text(vm.label(local))})
            Surface(shape=RoundedCornerShape(18.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                    Row(Modifier.fillMaxWidth().clickable(enabled=old==null){ picking="phone" }.padding(vertical=12.dp)) {
                        Location(Icons.Rounded.PhoneAndroid,old?.local ?: "本机 · ${local.path}")
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth().clickable(enabled=old==null){ picking="net" }.padding(vertical=12.dp)) {
                        Location(Icons.Rounded.Dns, if (old != null) old.server + "/" + old.remote else
                            if (vol == null) "选择网络文件夹" else vol.title + "/" + remote!!.relativeTo(vol.root).path)
                    }
                }
            }
            if (old == null) Text(if (ready) "点路径可更换文件夹。请确认范围，所有子目录都会参与同步。" else
                if (vol == null && vm.volumes.isEmpty()) "请先从侧栏连接 SMB 或 WebDAV，再返回创建任务。"
                else "点“选择网络文件夹”，选择服务器和同步目录。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Text("同步方向", fontWeight=FontWeight.Bold)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Direction.entries.forEach { value -> FilterChip(mode==value,{
                    if (mode != value) {
                        mode = value
                        propagateDeletes = value == Direction.BOTH
                    }
                },{Text(value.label)}) }
            }
            Text(when(mode){
                Direction.ADD -> "每个相对路径只备份一次。同名文件不覆盖，服务器删除后不补传，手机删除不影响备份。"
                Direction.UP -> "以手机为准上传新增和修改。只在服务器上删除的文件和文件夹，下次同步会从手机补回。"
                Direction.DOWN -> "下载服务器新增和修改的文件。手机上手动删除后，服务器原文件不变就不再下载。"
                Direction.BOTH -> "双向同步新增和修改。一边删除、另一边修改时保留修改并报告冲突。"
            } + " 跳过隐藏项和临时文件。",style=MaterialTheme.typography.bodySmall)
            if (mode != Direction.ADD) {
                Row(verticalAlignment=Alignment.CenterVertically) {
                    Text(when (mode) {
                        Direction.UP -> "手机删除时一并删除服务器副本"
                        Direction.DOWN -> "服务器删除时一并删除手机副本"
                        else -> "双向同步删除"
                    },Modifier.weight(1f))
                    Switch(propagateDeletes, { propagateDeletes = it })
                }
                Text(when {
                    propagateDeletes -> "仅跟随本模式下已同步的删除。" +
                        if (trash.enabled) "另一端未修改的项目会进入同步回收站。" else "另一端未修改的项目会永久删除。"
                    mode == Direction.UP -> "手机删除文件时，保留服务器上的副本。"
                    else -> "删除不传到另一端，未修改的旧文件也不会自动补回。"
                },
                    style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.primary)
            }
            OutlinedButton({ settings = true }, Modifier.fillMaxWidth()) {
                Text(if (trash.enabled) "同步回收站 · ${trash.deletedDays} 天 · ${trash.limit/GIB} GB" else "同步回收站已关闭 · 设置")
            }
            Text("运行方式",fontWeight=FontWeight.Bold)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Timing.entries.forEach { value -> FilterChip(timing==value,{timing=value},{Text(value.label)}) }
            }
            if (timing==Timing.PERIODIC) FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf(15,30,60,180,720,1440).forEach { n ->
                    FilterChip(minutes==n,{minutes=n},{Text(if (n<60) "$n 分钟" else "${n/60} 小时")})
                }
            }
            if (timing==Timing.LIVE) Text("本机变动触发，前台每 45 秒补查。后台约每 15 分钟补查，实际时间受系统调度影响。",
                style=MaterialTheme.typography.bodySmall)
            Row(verticalAlignment=Alignment.CenterVertically) { Text("仅 Wi-Fi",Modifier.weight(1f)); Switch(wifi,{wifi=it}) }
            if (timing!=Timing.MANUAL) Row(verticalAlignment=Alignment.CenterVertically) {
                Text("自动任务仅充电时运行",Modifier.weight(1f)); Switch(charging,{charging=it})
            }
            if (vol is DavVolume || old?.server?.startsWith("WebDAV") == true)
                Text("WebDAV 续传取决于服务器。无法分段写入时，仅中断的文件需整份重传。", color=MaterialTheme.colorScheme.primary)
            Text("保存后，任务登录信息会用 Android 密钥库加密保存在本机。自动任务保存后开始运行。" +
                if (trash.enabled) "覆盖前的旧版本保留 ${trash.versionDays} 天，超限可能提前清理。" else "关闭回收站后不保留新副本。",
                style=MaterialTheme.typography.bodySmall)
            if (error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        }
        Button({
            busy = true
            scope.launch {
                try {
                    val title = name.trim().ifEmpty { vm.label(local) }
                    val plan = if (old != null) old.copy(name=title,mode=mode,timing=timing,minutes=minutes,wifi=wifi,charging=charging)
                    else {
                        val login = vm.account(requireNotNull(vol))
                        withContext(Dispatchers.IO) {
                            store.create(title,local,requireNotNull(remote),vol,login,mode,timing,minutes,wifi,charging)
                        }
                    }
                    save(plan.copy(propagateDeletes = propagateDeletes && mode != Direction.ADD, trash = trash))
                } catch (e: Exception) { error = e.message ?: "保存失败" }
                finally { busy = false }
            }
        },Modifier.fillMaxWidth().padding(vertical=12.dp).height(48.dp),enabled=ready && !busy) {
            Text(if(busy) "正在保存…" else if (timing == Timing.MANUAL || old?.paused == true) "保存任务" else "保存并启用自动同步")
        }
    }
}

@Composable
private fun Picker(vm: BrowserModel, initial: File?, phone: Boolean, cancel: () -> Unit, choose: (File) -> Unit) {
    var dir by remember { mutableStateOf(initial) }
    val volume = dir?.let(vm::remote)
    val root = if (phone) vm.root else volume?.root
    fun up() {
        when {
            dir == null -> cancel()
            dir != root -> dir = dir?.parentFile
            phone -> cancel()
            else -> dir = null
        }
    }
    BackHandler { up() }
    val here = dir
    val serverRoot = volume is SmbVolume && here != null && volume.serverRoot(here)
    var reload by remember(here) { mutableIntStateOf(0) }
    var descending by remember { mutableStateOf(vm.descending) }
    var failure by remember(here, reload) { mutableStateOf("") }
    val roots = if (here == null) vm.volumes.map { it.root } else emptyList()
    val folders by key(here, reload, roots) {
        produceState<List<File>?>(null) {
            try {
                value = if (here == null) roots else withContext(Dispatchers.IO) {
                    val entries = when {
                        phone -> LocalFiles(vm.root).list(here)
                        volume is SmbVolume -> volume.listDirectory(here, refresh = reload > 0,
                            reconnect = reload > 0 && !serverRoot, browsing = true)
                        else -> requireNotNull(volume) { "连接已断开，请返回侧栏重新连接" }.list(here)
                    }
                    arrange(entries.filter { it.folder }, Order.NAME, false, false, "").map { it.file }
                }
            } catch(e: CancellationException) { throw e }
            catch(e: Exception) { failure=e.message ?: "无法读取"; value=emptyList() }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp)) {
        Row(verticalAlignment=Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack,"上一级"){up()}
            Text(if(phone) "本机目录" else "网络目录", Modifier.weight(1f),fontSize=20.sp)
            TextButton(cancel) { Text("取消") }
        }
        Text(if (here==null) "选择已连接的服务器" else if(phone || volume == null) here.path else
            volume.title + "/" + here.relativeTo(volume.root).path,Modifier.padding(12.dp),
            maxLines=3, overflow=TextOverflow.Ellipsis)
        if (failure.isNotBlank()) {
            Text(failure,color=MaterialTheme.colorScheme.error)
            Row {
                OutlinedButton({ reload++ }) { Text(if (volume is SmbVolume) "重新连接" else "重试") }
                if (serverRoot && reload > 0) TextButton({ reload = 0 }) { Text("使用上次的共享列表") }
            }
        } else if (here != null && folders != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (serverRoot) "请先进入共享" else "${folders.orEmpty().size} 个文件夹",
                    Modifier.weight(1f), style=MaterialTheme.typography.bodySmall)
                TextButton({ descending = !descending }) { Text(if (descending) "名称 ↓ 降序" else "名称 ↑ 升序") }
                if (serverRoot) Tool(Icons.Rounded.Refresh, "刷新共享列表") { reload++ }
            }
        }
        if (folders == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (dir == null && vm.volumes.isEmpty()) Text(if (vm.managingConnections) "正在读取已保存的连接…" else "请先返回侧栏连接服务器。")
        key(here, descending) { LazyColumn(Modifier.weight(1f)) {
            val shown = folders.orEmpty()
            items(if (descending && here != null) shown.asReversed() else shown,key={it.path}) { file ->
                Row(Modifier.fillMaxWidth().clickable { dir=file }.padding(16.dp)) {
                    Location(Icons.Rounded.Folder,vm.label(file))
                }
            }
        } }
        Button({here?.let(choose)},Modifier.fillMaxWidth(),enabled=here!=null && folders!=null && failure.isBlank() &&
            !serverRoot) { Text("选择此文件夹") }
    }
}
