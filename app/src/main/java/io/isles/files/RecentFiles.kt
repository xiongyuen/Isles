package io.isles.files

import android.content.Context
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray

class RecentFiles(private val context: Context, private val root: File) {
    private val prefs = context.getSharedPreferences("local-recents", Context.MODE_PRIVATE)

    private fun paths(): List<String> {
        val data = JSONArray(prefs.getString("paths", "[]") ?: "[]")
        return List(data.length()) { data.getString(it) }
    }

    @Synchronized fun remember(file: File) {
        if (!file.toPath().startsWith(root.toPath())) return
        val entries = (listOf(file.path) + paths()).distinct().take(100)
        prefs.edit().putString("paths", JSONArray(entries).toString()).apply()
    }

    @Synchronized fun clear() { prefs.edit().remove("paths").apply() }

    @Synchronized fun relocate(old: File, target: File?) {
        val before = paths()
        if (old.path !in before) return
        val entries = before.mapNotNull { if (it == old.path) target?.path else it }.distinct()
        prefs.edit().putString("paths", JSONArray(entries).toString()).apply()
    }

    @Suppress("DEPRECATION")
    fun list(opened: Boolean, hidden: Boolean): List<Entry> {
        val results = linkedMapOf<File, Entry>()
        fun add(path: String) {
            val file = File(path)
            if (!file.toPath().startsWith(root.toPath()) || (!hidden && path.contains("/."))) return
            if (!file.isFile || !file.canRead() || file.canonicalFile != file) return
            results[file] = Entry(file, false, file.length(), file.lastModified())
        }
        if (opened) paths().forEach { runCatching { add(it) } }
        else {
            val c = MediaStore.Files.getContentUri("external")
            val field = MediaStore.MediaColumns.DATA
            context.contentResolver.query(c, arrayOf(field), "$field LIKE ? AND _size > 0",
                arrayOf(root.path + "/%"), "${MediaStore.MediaColumns.DATE_MODIFIED} DESC")?.use { cursor ->
                while (results.size < 150 && cursor.moveToNext()) {
                    val path = cursor.getString(0) ?: continue
                    runCatching { add(path) }
                }
            }
        }
        return results.values.toList()
    }
}

private enum class RecentAction(val label: String, val icon: ImageVector) {
    COPY("复制", Icons.Rounded.ContentCopy),
    MOVE("移动", Icons.Rounded.ContentCut),
    INFO("属性", Icons.Rounded.Info),
    DELETE("删除", Icons.Rounded.DeleteOutline)
}

@Composable
fun RecentScreen(vm: BrowserModel, open: (File) -> Unit, host: SnackbarHostState) {
    var opened by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf(false) }
    var clear by remember { mutableStateOf(false) }
    var selected by remember(opened, refresh, vm.recentRevision) { mutableStateOf(emptySet<Entry>()) }
    var properties by remember { mutableStateOf(emptyList<Entry>()) }
    var deleting by remember { mutableStateOf(emptyList<Entry>()) }
    val recent by key(opened, refresh, vm.recentRevision) {
        produceState<List<Entry>?>(null) {
            error = false
            try { value = vm.recentFiles(opened) }
            catch (e: java.util.concurrent.CancellationException) { throw e }
            catch (_: Exception) { error = true; value = emptyList() }
        }
    }
    val selecting = selected.isNotEmpty()
    fun back() { if (selecting) selected = emptySet() else vm.recent = false }
    fun toggle(item: Entry) { selected = if (item in selected) selected - item else selected + item }
    fun act(action: RecentAction, items: List<Entry>) {
        when (action) {
            RecentAction.COPY -> vm.stageRecent(items, false)
            RecentAction.MOVE -> vm.stageRecent(items, true)
            RecentAction.DELETE -> deleting = items
            RecentAction.INFO -> properties = items
        }
    }
    BackHandler { back() }
    Scaffold(snackbarHost = { SnackbarHost(host) }, bottomBar = {
        if (selecting) Surface(shadowElevation = 8.dp) {
            Row(Modifier.fillMaxWidth().navigationBarsPadding()) {
                RecentAction.entries.forEach { action ->
                    FileAction(action.icon, action.label) { act(action, selected.toList()) }
                }
            }
        }
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tool(if (selecting) Icons.Rounded.Close else Icons.AutoMirrored.Rounded.ArrowBack,
                    if (selecting) "退出选择" else "返回") { back() }
                Text(if (selecting) "已选 ${selected.size} 项" else "最近文件",
                    Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 21.sp)
                if (selecting) {
                    TextButton({ selected = recent.orEmpty().toSet() - selected }) { Text("反选") }
                    TextButton({ selected = recent.orEmpty().toSet() }) { Text("全选") }
                } else {
                    if (opened && !recent.isNullOrEmpty()) TextButton({ clear = true }) { Text("清空记录") }
                    Tool(Icons.Rounded.Refresh, "刷新") { refresh++ }
                }
            }
            Row(Modifier.padding(horizontal = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilterChip(!opened, { opened = false }, { Text("最近修改") }, enabled = !selecting)
                FilterChip(opened, { opened = true }, { Text("最近打开") }, enabled = !selecting)
            }
            when {
                recent == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                recent.isNullOrEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(when {
                        error -> "无法读取最近文件，请检查存储权限"
                        opened -> "在双屿中打开的本机文件会显示在这里"
                        else -> "系统索引中没有可用文件"
                    })
                }
                else -> key(opened) {
                    LazyColumn {
                        items(recent.orEmpty(), key = { it.file.path }) { item ->
                            val dir = item.file.parentFile ?: vm.root
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.weight(1f)) {
                                    FileCell(item, false, item in selected, null, true,
                                        dir.relativeTo(vm.root).path.ifEmpty { "内部存储" }, {
                                            if (selecting) toggle(item) else {
                                                vm.open(item, open, recent.orEmpty())
                                                if (opened) refresh++
                                            }
                                        }, { toggle(item) })
                                }
                                if (!selecting) Box {
                                    var menu by remember { mutableStateOf(false) }
                                    Tool(Icons.Rounded.MoreVert, "文件操作") { menu = true }
                                    DropdownMenu(menu, { menu = false }) {
                                        RecentAction.entries.forEach { action ->
                                            DropdownMenuItem({ Text(action.label) }, {
                                                menu = false
                                                act(action, listOf(item))
                                            }, leadingIcon = { Icon(action.icon, null) })
                                        }
                                        HorizontalDivider()
                                        DropdownMenuItem({ Text("打开所在文件夹") }, {
                                            menu = false
                                            vm.recent = false
                                            vm.navigate(dir)
                                        }, leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (properties.isNotEmpty()) RecentProperties(properties) { properties = emptyList() }
    if (deleting.isNotEmpty()) AlertDialog({ deleting = emptyList() },
        title = { Text("永久删除 ${deleting.size} 个文件？") },
        text = {
            Text("将从手机中删除以下原文件，无法撤销。\n\n" +
                deleting.joinToString("\n\n") { it.file.path }, Modifier.verticalScroll(rememberScrollState()))
        },
        confirmButton = {
            TextButton({
                vm.deleteRecent(deleting)
                deleting = emptyList()
                selected = emptySet()
            }) { Text("永久删除", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton({ deleting = emptyList() }) { Text("取消") } })
    if (clear) AlertDialog({ clear = false }, title = { Text("清空最近打开记录？") },
        text = { Text("保留手机上的全部文件。") },
        confirmButton = { TextButton({ vm.clearRecent(); refresh++; clear = false }) { Text("清空记录") } },
        dismissButton = { TextButton({ clear = false }) { Text("取消") } })
}

@Composable
private fun RecentProperties(entries: List<Entry>, dismiss: () -> Unit) {
    val details = remember(entries) {
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)
        entries.joinToString("\n\n") { entry ->
            buildString {
                appendLine(entry.name)
                appendLine("路径  ${entry.file.path}")
                appendLine("类型  ${entry.file.extension.ifEmpty { "无扩展名" }}")
                appendLine("大小  ${bytes(entry.size)}（${entry.size} 字节）")
                append("修改时间  " + if (entry.modified > 0) date.format(Date(entry.modified)) else "未知")
            }
        }
    }
    AlertDialog(dismiss, title = { Text(if (entries.size == 1) "文件属性" else
        "${entries.size} 个文件 · ${bytes(entries.sumOf { it.size })}") },
        text = { SelectionContainer { Text(details, Modifier.verticalScroll(rememberScrollState())) } },
        confirmButton = { TextButton(dismiss) { Text("关闭") } })
}
