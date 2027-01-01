package io.isles.files

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import coil.request.videoFrameMillis
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.*

fun bytes(amount: Long): String {
    if (amount < 0) return "大小未知"
    var n = amount.toDouble()
    var i = 0
    val units = listOf("B", "KB", "MB", "GB", "TB", "PB")
    while (n >= 1024 && i < units.lastIndex) { n /= 1024; i++ }
    return String.format(Locale.ROOT, if (i == 0 || n >= 100) "%.0f %s" else "%.1f %s", n, units[i])
}

@Composable
fun FilePane(vm: BrowserModel, index: Int, open: (File) -> Unit) {
    val p = vm.panes[index]
    val dir = p.dir
    val colors = MaterialTheme.colorScheme
    fun go(target: File) { vm.activate(index); vm.navigate(target) }
    val top = vm.base(dir)
    val volume = vm.remote(dir)
    val mesh by MeshStore.changes.collectAsState()
    val mappedSmb = volume is SmbVolume && mesh?.takeIf { it.enabled }?.targets
        ?.containsKey(vm.profile(volume)?.login?.serverHost()) == true
    // Don't start pulling photos from folders the user is just passing through.
    val previewsReady by produceState(!mappedSmb,dir,mappedSmb,vm.meshPreviews,p.loading) {
        value = !mappedSmb
        if (mappedSmb && vm.meshPreviews && !p.loading) {
            kotlinx.coroutines.delay(450)
            value = true
        }
    }
    val crumbs = remember(dir) { generateSequence(dir) { if (it == top) null else it.parentFile }.toList().reversed() }
    val scroll = rememberScrollState()
    LaunchedEffect(dir, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (dir != top) Tool(Icons.Rounded.ArrowUpward, "上一级") { go(dir.parentFile ?: top) }
            Row(Modifier.weight(1f).horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                crumbs.forEachIndexed { i, file ->
                    if (i > 0) Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp), colors.onSurfaceVariant)
                    Text(vm.label(file), Modifier.clickable { go(file) }.padding(horizontal = 6.dp, vertical = 12.dp),
                        color = if (file == dir) colors.primary else colors.onSurfaceVariant,
                        fontWeight = if (file == dir) FontWeight.SemiBold else FontWeight.Normal, fontSize = 14.sp)
                }
            }
            if (top == vm.root) Tool(if (dir.path in vm.favorites) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                "切换收藏") { vm.favorite(dir) }
            Tool(Icons.Rounded.Refresh, "刷新") { vm.refreshFolder(index) }
        }
        Surface(Modifier.fillMaxSize(), shape = RoundedCornerShape(topStart = 21.dp, topEnd = 21.dp)) {
            Column {
                if (mappedSmb && vm.active == index) MeshFolderStatus(vm,volume)
                Row(Modifier.fillMaxWidth().padding(start = 17.dp, end = 12.dp, top = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    val status = p.progress
                    Text(when {
                        status != null && p.loading -> "已搜 ${status.folders} 个目录 · ${status.hits} 项"
                        status != null -> "找到 ${status.hits} 项" + if (status.skipped > 0) " · 跳过 ${status.skipped} 个目录" else ""
                        p.loading -> "正在读取…"
                        else -> "${p.items.size} 个项目"
                    },
                        Modifier.weight(1f), color = colors.onSurfaceVariant, fontSize = 13.sp)
                    TextButton({ vm.activate(index); vm.dialog = Dialog.DISPLAY }) {
                        Text(vm.order.label, fontSize = 13.sp)
                        Icon(Icons.Rounded.ArrowDropDown, "选择排序方式", Modifier.size(18.dp))
                    }
                    TextButton({ vm.activate(index); vm.sort(reverse = !vm.descending) }) {
                        Icon(if (vm.descending) Icons.Rounded.ArrowDownward else Icons.Rounded.ArrowUpward,
                            null, Modifier.size(16.dp))
                        Text(if (vm.descending) "降序" else "升序", fontSize = 13.sp)
                    }
                }
                if (p.loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                else HorizontalDivider(color = colors.outlineVariant)
                if (p.items.isEmpty()) {
                    Column(Modifier.fillMaxSize().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (!p.loading) {
                            Icon(if (p.error == null) Icons.Rounded.FolderOpen else Icons.Rounded.ErrorOutline,
                                null, Modifier.size(56.dp), colors.onSurfaceVariant)
                            Text(p.error ?: if (!p.search.isNullOrBlank()) "没有匹配的项目" else "文件夹为空",
                                Modifier.padding(vertical = 16.dp), color = colors.onSurfaceVariant)
                            if (p.error != null) {
                                if (volume != null && MeshStore.saved?.targets?.containsKey(vm.profile(volume)?.login?.serverHost()) == true)
                                    TextButton({ vm.meshSettings = true }) { Text("检查异地组网") }
                                if (volume is SmbVolume) Button({ vm.activate(index); vm.reconnect(volume) }) {
                                    Text("重新连接")
                                }
                                if (volume is DavVolume) Button({ vm.activate(index); vm.refreshFolder(index) }) {
                                    Text("重试连接")
                                }
                                if (volume != null) TextButton({ vm.activate(index); vm.showLogin(volume.protocol, volume) }) {
                                    Text("重新登录")
                                }
                                OutlinedButton({ go(top) }) { Text("返回根目录") }
                            }
                        }
                    }
                } else key(dir, p.search, vm.grid, vm.order, vm.descending, vm.hidden) {
                    val first = if (p.search == null) p.scroll[dir] else null
                    val state = rememberLazyGridState(first?.first ?: 0, first?.second ?: 0)
                    if (p.search == null) LaunchedEffect(state) {
                        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
                            .collect { p.scroll[dir] = it }
                    }
                    val grid = vm.grid
                    LazyVerticalGrid(if (grid) GridCells.Adaptive(100.dp) else GridCells.Fixed(1),
                        state = state, contentPadding = PaddingValues(bottom = 90.dp, top = 4.dp)) {
                        items(p.items, key = { it.file.path }) { item ->
                            FileCell(item, grid, item.file in vm.selected, volume,
                                volume == null || (vm.active == index && !state.isScrollInProgress && vm.work == null &&
                                    (!mappedSmb || vm.meshPreviews && previewsReady)),
                                if (!p.search.isNullOrBlank()) item.file.parentFile?.relativeTo(dir)?.path?.ifEmpty { "当前目录" } else null, {
                                vm.activate(index)
                                when {
                                    vm.selected.isNotEmpty() -> vm.toggle(item.file)
                                    item.folder -> go(item.file)
                                    else -> vm.open(item, open)
                                }
                            }, { vm.activate(index); vm.toggle(item.file) })
                        }
                    }
                }
            }
        }
    }
}

private fun iconOf(entry: Entry): Pair<ImageVector, Color> {
    if (entry.folder) return Icons.Rounded.Folder to Color(0xFFF0AD41)
    return when (entry.file.extension.lowercase()) {
        "jpg","jpeg","png","gif","webp","heif","heic","bmp","avif","dng" -> Icons.Rounded.Image to Color(0xFF22A986)
        "mp4","mov","avi","mkv","webm","flv","3gp","m4v","ts","mpeg","mpg" -> Icons.Rounded.PlayCircle to Color(0xFF875DDD)
        "mp3","wav","flac","m4a","ogg" -> Icons.Rounded.MusicNote to Color(0xFFDE659A)
        "zip","7z","rar","tar","gz" -> Icons.Rounded.FolderZip to Color(0xFFCE893A)
        "pdf" -> Icons.Rounded.PictureAsPdf to Color(0xFFE25A51)
        "apk" -> Icons.Rounded.Android to Color(0xFF48A36D)
        "doc","docx","md","txt","xls","xlsx","ppt","pptx" -> Icons.Rounded.Description to Color(0xFF4C84DA)
        else -> Icons.Rounded.InsertDriveFile to Color(0xFF899BB9)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FileCell(entry: Entry, grid: Boolean, selected: Boolean, volume: NetworkVolume?, fetch: Boolean, location: String?,
                     click: () -> Unit, hold: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = remember(entry) { iconOf(entry) }
    val date = remember(entry.modified) {
        if (entry.modified <= 0L) "" else SimpleDateFormat("yyyy/MM/dd  HH:mm", Locale.CHINA).format(Date(entry.modified))
    }
    val mod = Modifier.fillMaxWidth().padding(horizontal = 5.dp, vertical = 1.dp)
        .clip(RoundedCornerShape(13.dp)).background(if (selected) colors.primaryContainer else Color.Transparent)
        .combinedClickable(onClick = click, onLongClick = hold, onLongClickLabel = "选择")
    @Composable fun art() {
        val video = icon == Icons.Rounded.PlayCircle
        val media = video || icon == Icons.Rounded.Image
        val frame = if (grid) Modifier.fillMaxWidth().aspectRatio(1f) else Modifier.size(48.dp)
        Box(frame.clip(RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            if (media && volume != null) {
                val bitmap = remoteThumbnail(volume, entry, video, fetch)
                if (bitmap == null) Icon(icon, null, Modifier.size(36.dp), tint)
                else {
                    Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    if (video) Icon(Icons.Rounded.PlayArrow, "视频",
                        Modifier.align(Alignment.BottomStart).padding(4.dp)
                            .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                            .padding(2.dp).size(17.dp), Color.White)
                }
            } else if (media) {
                val context = LocalContext.current
                val request = remember(entry, grid, context) {
                    val edge = if (grid) 384 else 160
                    ImageRequest.Builder(context)
                        .data(entry.file)
                        .size(edge, edge)
                        .memoryCacheKey("${entry.file.path}:${entry.modified}:${entry.size}:$edge")
                        .apply { if (video) {
                            decoderFactory(VideoFrameDecoder.Factory())
                            videoFrameMillis(500)
                        } }.build()
                }
                var loaded by remember(request) { mutableStateOf(false) }
                if (!loaded) Icon(icon, null, Modifier.size(36.dp), tint)
                AsyncImage(model = request, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(), onSuccess = { loaded = true }, onError = { loaded = false })
                if (video && loaded) Icon(Icons.Rounded.PlayArrow, "视频",
                    Modifier.align(Alignment.BottomStart).padding(4.dp)
                        .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
                        .padding(2.dp).size(17.dp), Color.White)
            } else Icon(icon, null, Modifier.size(if (grid) 54.dp else 40.dp), tint)
            if (selected) Icon(Icons.Rounded.CheckCircle, "已选择",
                Modifier.align(Alignment.TopEnd).padding(2.dp)
                    .background(colors.surface, RoundedCornerShape(50)).size(24.dp), colors.primary)
        }
    }
    @Composable fun pathLabel() {
        if (location != null) Text(location, maxLines = 1, overflow = TextOverflow.Ellipsis,
            fontSize = 11.sp, color = colors.primary, lineHeight = 16.sp)
    }
    if (grid) {
        Column(mod.padding(vertical = 6.dp, horizontal = 1.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            art()
            Text(entry.name, Modifier.padding(top = 6.dp), fontSize = 13.sp,
                maxLines = 1, lineHeight = 18.sp, overflow = TextOverflow.Ellipsis,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            pathLabel()
        }
    } else {
        Row(mod.padding(horizontal = 11.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            art()
            Column(Modifier.padding(start = 13.dp, end = 6.dp).weight(1f)) {
                Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 16.sp,
                    fontWeight = FontWeight.Medium)
                pathLabel()
                val sub = listOfNotNull(if (entry.folder) null else bytes(entry.size), date.ifEmpty { null })
                if (sub.isNotEmpty()) Text(sub.joinToString("   ·   "), Modifier.padding(top = 3.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant, fontSize = 12.sp)
            }
            if (entry.folder) Icon(Icons.Rounded.ChevronRight, null, Modifier.size(19.dp), colors.onSurfaceVariant)
        }
    }
}
