package io.isles.files

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TrashSettings(initial: TrashPolicy, close: () -> Unit, save: (TrashPolicy) -> Unit) {
    var policy by remember { mutableStateOf(initial) }
    var confirm by remember { mutableStateOf(false) }
    @Composable fun options(title: String, values: List<Int>, unit: String, current: Int, select: (Int) -> Unit) {
        Text(title, fontWeight = FontWeight.SemiBold)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (n in values) FilterChip(n == current, { select(n) }, { Text("$n $unit") })
        }
    }
    if (confirm) {
        AlertDialog({ confirm = false }, title = { Text(if (!policy.enabled) "关闭同步回收站？" else "缩短保存范围？") },
            text = { Text(if (!policy.enabled) "接下来的同步删除将永久移除文件，覆盖时也不保留旧版本。已有副本仍按原规则清理。"
                else "超出新期限或容量的副本会在清理时永久删除。请先恢复需要的文件。") },
            confirmButton = { TextButton({ save(policy) }) {
                Text(if (policy.enabled) "确认调整" else "确认关闭", color = MaterialTheme.colorScheme.error)
            } }, dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
        return
    }
    AlertDialog(close, title = { Text("回收站设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("保留同步副本", Modifier.weight(1f))
                Switch(policy.enabled, { policy = if (it) policy.copy(enabled = true) else initial.copy(enabled = false) })
            }
            if (policy.enabled) {
                val days = listOf(1,3,7,15,30,60,90)
                options("同步删除保留时间",days,"天",policy.deletedDays) { policy = policy.copy(deletedDays = it) }
                options("历史版本保留时间",days,"天",policy.versionDays) { policy = policy.copy(versionDays = it) }
                options("手机与服务器合计上限", listOf(1,2,5,10,20,50,100),"GB",(policy.limit/GIB).toInt()) {
                    policy = policy.copy(limit = it * GIB)
                }
                Text("从移入时开始计时。超限先清最早的副本。单个副本大于上限时也可能立即清理。",
                    style = MaterialTheme.typography.bodySmall)
            } else {
                Text("关闭后同步删除不可恢复，旧版本也不会保留。已有副本仍按原规则清理。",
                    color = MaterialTheme.colorScheme.error)
            }
        }
    }, confirmButton = { TextButton({
        if ((!policy.enabled && initial.enabled) || policy.deletedDays < initial.deletedDays ||
            policy.versionDays < initial.versionDays || policy.limit < initial.limit) confirm = true
        else save(policy)
    }) { Text("确定") } }, dismissButton = { TextButton(close) { Text("取消") } })
}

@Composable
fun TrashScreen(initial: SyncPlan, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val store = remember { SyncStore(context) }
    val scope = rememberCoroutineScope()
    var plan by remember { mutableStateOf(initial) }
    var entries by remember { mutableStateOf(emptyList<TrashItem>()) }
    var inspection by remember { mutableStateOf<TrashCheck?>(null) }
    var retired by remember { mutableStateOf(emptyList<SyncTrash.Retired>()) }
    var reviewing by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var settings by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var restore by remember { mutableStateOf<TrashItem?>(null) }
    var legacy by remember { mutableStateOf(emptyList<LegacyCopy>()) }
    val fmt = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.CHINA) }
    val colors = MaterialTheme.colorScheme
    val usage = entries.sumOf { it.size }
    val policy = plan.trash
    val removable = entries.filter { it.committed }
    fun runTask(verify: Boolean = true, action: (SyncTrash) -> String) {
        if (busy) return
        busy = true
        message = ""
        if (verify) inspection = null
        scope.launch {
            try {
                if (entries.isEmpty()) {
                    entries = withContext(Dispatchers.IO) { TrashIndex(store.book(plan.id)).items() }
                }
                val (result, checked) = withTaskTrash(context, plan) { trash ->
                    val result = try { action(trash) }
                    catch (e: CancellationException) { throw e }
                    catch (e: Exception) { e.message ?: "操作未完成" }
                    result to if (verify) trash.inspect() else null
                }
                if (verify) inspection = checked
                message = listOfNotNull(result.takeIf { it.isNotBlank() },
                    checked?.removed?.takeIf { it > 0 }?.let { "已移除 $it 条失效记录" }).joinToString("\n")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { message = "未能核对回收站 · " + (e.message ?: "请刷新重试") }
            finally {
                try {
                    entries = withContext(Dispatchers.IO) { TrashIndex(store.book(plan.id)).items() }
                    plan = store.find(plan.id) ?: plan
                } catch (e: Exception) { message = "读取记录失败" }
                busy = false
            }
        }
    }
    fun summary(result: PurgeResult) = "清理 ${result.count} 项，释放 ${bytes(result.bytes)}" +
        (result.failures.firstOrNull()?.let { "\n部分项目未清理 · $it" } ?: "")
    LaunchedEffect(Unit) { runTask { "" } }
    val report = inspection
    val pending = report?.pending.orEmpty()
    if (reviewing && pending.isNotEmpty()) {
        ReviewCopies(plan, pending, { reviewing = false }, { copy ->
            reviewing = false
            runTask { "已恢复到${copy.side}同步目录 · " + it.restoreUntracked(copy) }
        }, { selection ->
            reviewing = false
            runTask { summary(it.purgeUntracked(selection)) }
        })
        return
    }
    if (retired.isNotEmpty() && !busy) {
        AlertDialog(onDismissRequest = { retired = emptyList() },
            title = { Text("清理已废弃的断点？") },
            text = { Text("本任务共 ${retired.size} 项，${bytes(retired.sumOf { it.stamp.size })}。将永久删除这些临时文件，保留仍可续传的断点。") },
            confirmButton = { TextButton({
                val selection = retired
                retired = emptyList()
                runTask(false) { summary(it.purgeRetired(selection)) }
            }) { Text("永久清理") } },
            dismissButton = { TextButton({ retired = emptyList() }) { Text("取消") } })
    }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回", back)
            Text("同步回收站", Modifier.weight(1f), fontSize = 21.sp, fontWeight = FontWeight.Bold)
            IconButton({ runTask { "" } },enabled = !busy) { Icon(Icons.Rounded.Refresh, "重新核对两端") }
            IconButton({ settings = true },enabled = !busy) { Icon(Icons.Rounded.Settings, "回收站设置") }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (message.isNotBlank()) Text(message, Modifier.fillMaxWidth().padding(vertical = 6.dp), maxLines = 4,
            overflow = TextOverflow.Ellipsis, color = colors.primary, style = MaterialTheme.typography.bodySmall)
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp),
            contentPadding = PaddingValues(vertical = 10.dp)) {
            item {
                Surface(shape = RoundedCornerShape(20.dp), color = colors.primaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(plan.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("本任务 · ${entries.size} 项 · ${bytes(usage)} / ${policy.limit/GIB} GB",
                            fontWeight = FontWeight.Bold, fontSize = 20.sp)
                        LinearProgressIndicator({ (usage.toFloat()/policy.limit).coerceIn(0f,1f) }, Modifier.fillMaxWidth())
                        Text(if (policy.enabled) "删除副本 ${policy.deletedDays} 天 · 历史版本 ${policy.versionDays} 天"
                            else "已关闭，新删除和覆盖不再保留副本", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton({
                            runTask(false) { trash ->
                                val found = trash.retired()
                                scope.launch { retired = found }
                                if (found.isEmpty()) "未发现本任务登记的废弃断点" else "已核对废弃断点"
                            }
                        }, enabled = !busy) { Text("检查废弃断点") }
                        Text("手机与服务器合计。超限先清最早的副本，暂停任务时暂停自动清理。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
                Spacer(Modifier.height(12.dp))
                if (report != null) {
                    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainer) {
                        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("实际目录占用", fontWeight = FontWeight.SemiBold)
                            for (side in report.bins) {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    Text(if (side.phone) "手机" else "服务器", color = colors.onSurfaceVariant)
                                    Text(side.error?.let { "未完全核对 · $it" } ?: "${side.count} 项 · ${bytes(side.bytes)}",
                                        color = if (side.error == null) colors.onSurface else colors.error)
                                }
                            }
                            val protectedCount = report.bins.sumOf { it.protectedCount }
                            if (protectedCount > 0) Text("包含其他任务或无法识别的 $protectedCount 项，已保护。",
                                style = MaterialTheme.typography.bodySmall)
                            if (pending.isNotEmpty()) {
                                HorizontalDivider()
                                Text("有 ${pending.size} 项缺少任务记录，清空本任务时会保留。", style = MaterialTheme.typography.bodySmall)
                                FilledTonalButton({ reviewing = true }, Modifier.fillMaxWidth(), enabled = !busy) {
                                    Text("查看待核对副本 · ${bytes(pending.sumOf { it.size })}")
                                }
                            }
                        }
                    }
                } else if (busy) Text("正在核对手机和服务器…", Modifier.padding(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton({ runTask { summary(it.purge()) } },enabled = !busy && removable.isNotEmpty()) { Text("按规则清理") }
                    TextButton({ runTask { trash ->
                        val found = trash.legacy()
                        if (found.isNotEmpty()) scope.launch { legacy = found }
                        if (found.isEmpty()) "没有找到旧版副本" else ""
                    } },enabled = !busy && policy.enabled) { Text("扫描旧副本") }
                    TextButton({ clear = true },enabled = !busy && removable.isNotEmpty()) {
                        Text("清空本任务", color = if (removable.isEmpty()) colors.outline else colors.error)
                    }
                }
                if (entries.isEmpty() && !busy) Text(
                    if (report?.empty == true) "已核对，手机和服务器回收站均为空" else "本任务没有已登记的副本",
                    Modifier.padding(12.dp), color = colors.onSurfaceVariant)
            }
            items(entries, key = { it.id }) { item ->
                Surface(shape = RoundedCornerShape(16.dp)) {
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(if (item.folder) Icons.Rounded.Folder else Icons.AutoMirrored.Rounded.InsertDriveFile, null,
                                Modifier.size(20.dp), tint = colors.primary)
                            Text(item.name, Modifier.weight(1f).padding(start = 8.dp), fontWeight = FontWeight.SemiBold,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                            TextButton({ restore = item },enabled = !busy) { Text("恢复") }
                        }
                        Text("${item.side} · ${item.kind.title} · ${bytes(item.size)} · ${fmt.format(Date(item.saved))}",
                            style = MaterialTheme.typography.bodySmall, color = colors.primary)
                        Text(item.path, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        if (!item.committed) Text("上次操作中断，已保护，不自动清理",color = colors.error)
                        else {
                            val days = if (item.kind == TrashKind.DELETED) policy.deletedDays else policy.versionDays
                            Text("到期时间 " + fmt.format(Date(item.saved + days * 86400000L)),
                                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
    if (settings) TrashSettings(policy, { settings = false }) { next ->
        settings = false
        val updated = plan.copy(trash = next)
        runTask(verify = false) { store.save(updated); "设置已保存，下一次清理时执行" }
    }
    restore?.let { item ->
        AlertDialog({ restore = null },title = { Text("恢复到${item.side}？") },
            text = { Text("${item.path}\n\n同名文件会保留，恢复的副本自动改名。恢复后会再次参与同步。") },
            confirmButton = { TextButton({ restore = null; runTask { "已恢复 · " + it.restore(item) } }) { Text("恢复") } },
            dismissButton = { TextButton({ restore = null }) { Text("取消") } })
    }
    if (clear) AlertDialog({ clear = false },title = { Text("清空「${plan.name}」的回收站？") },
        text = { Text("将永久删除本任务在手机和服务器上的 ${removable.size} 项副本，合计 ${bytes(removable.sumOf { it.size })}。保留待核对副本、其他任务的文件和受保护的中断记录。完成后会复查两端。") },
        confirmButton = { TextButton({ clear = false; runTask { summary(it.purge(removable)) } }) {
            Text("永久清空", color = colors.error)
        } }, dismissButton = { TextButton({ clear = false }) { Text("取消") } })
    if (legacy.isNotEmpty()) AlertDialog({ legacy = emptyList() }, title = { Text("导入 ${legacy.size} 个旧副本？") },
        text = { Text("按旧版命名识别，请核对后导入。原名可能已截短。按导入时间起算，超出容量将立即清理最早的副本。\n\n" +
            legacy.joinToString("\n") { (if (it.phone) "手机" else "服务器") + " · " + it.path },
            Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton({
            val copies = legacy
            legacy = emptyList()
            runTask { it.importLegacy(copies); "已导入 ${copies.size} 项 · " + summary(it.purge()) }
        }) { Text("导入") } }, dismissButton = { TextButton({ legacy = emptyList() }) { Text("取消") } })
}

@Composable
private fun ReviewCopies(plan: SyncPlan, copies: List<UntrackedCopy>, back: () -> Unit,
                         recover: (UntrackedCopy) -> Unit, remove: (List<UntrackedCopy>) -> Unit) {
    var selected by remember(copies) { mutableStateOf(emptySet<UntrackedCopy>()) }
    var restore by remember { mutableStateOf<UntrackedCopy?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val date = remember { SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.CHINA) }
    BackHandler { back() }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.ArrowBack, "返回", back)
            Text("待核对副本 · ${copies.size} 项", Modifier.weight(1f), fontSize = 20.sp)
            TextButton({ selected = if (selected.size == copies.size) emptySet() else copies.toSet() }) {
                Text(if (selected.size == copies.size) "取消全选" else "全选")
            }
        }
        Text(plan.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(horizontal = 8.dp))
        Text("这些副本没有匹配的任务记录，可能来自已删除的任务或其他设备。原来的子目录未知，不会自动删除。",
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(8.dp))
        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 8.dp)) {
            items(copies, key = { "${it.phone}/${it.storedName}" }) { copy ->
                val chosen = copy in selected
                Surface(shape = RoundedCornerShape(16.dp),
                    color = if (chosen) colors.secondaryContainer else colors.surfaceContainer) {
                    Row(Modifier.fillMaxWidth().toggleable(chosen) { checked ->
                        selected = if (checked) selected + copy else selected - copy
                    }.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = chosen, onCheckedChange = null)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(copy.name, fontWeight = FontWeight.Medium)
                            Text("${copy.side} · ${if (copy.folder) "文件夹" else "文件"} · ${bytes(copy.size)}",
                                style = MaterialTheme.typography.bodySmall, color = colors.primary)
                            val time = if (copy.modified > 0) " · 修改于 ${date.format(Date(copy.modified))}" else ""
                            Text("编号 ${copy.storedName.take(8)}$time", style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton({ restore = copy }) { Text("恢复") }
                    }
                }
            }
        }
        Button({ confirm = true }, Modifier.fillMaxWidth().padding(vertical = 10.dp), enabled = selected.isNotEmpty(),
            colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError)) {
            Text(if (selected.isEmpty()) "选择要清理的副本" else "清理所选 ${selected.size} 项 · ${bytes(selected.sumOf { it.size })}")
        }
    }
    restore?.let { copy ->
        val path = if (copy.phone) plan.local else plan.server.trimEnd('/') + "/" + plan.remote
        AlertDialog({ restore = null }, title = { Text("恢复到${copy.side}同步根目录？") },
            text = { Text("${copy.name}\n\n$path\n\n原来的子目录未知，过长的名称可能已截短。同名时自动改名，恢复后会再次参与同步。") },
            confirmButton = { TextButton({ recover(copy) }) { Text("恢复") } },
            dismissButton = { TextButton({ restore = null }) { Text("取消") } })
    }
    if (confirm) AlertDialog({ confirm = false }, title = { Text("永久删除所选副本？") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("共 ${selected.size} 项，合计 ${bytes(selected.sumOf { it.size })}。无法确认是否另有原件。删除后无法撤销。")
                Spacer(Modifier.height(10.dp))
                for ((phone, group) in selected.groupBy { it.phone }) {
                    val path = if (phone) plan.local else plan.server.trimEnd('/') + "/" + plan.remote
                    Text("${group.first().side} · ${group.size} 项\n$path", style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(10.dp))
                for (copy in selected.take(8)) Text("${copy.side} · ${copy.name}")
                if (selected.size > 8) Text("另有 ${selected.size - 8} 项")
            }
        }, confirmButton = { TextButton({ remove(selected.toList()) }) { Text("永久删除", color = colors.error) } },
        dismissButton = { TextButton({ confirm = false }) { Text("取消") } })
}
