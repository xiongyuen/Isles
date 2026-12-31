package io.isles.files

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun GalleryScreen(gallery: Gallery, autoPreview: Boolean, back: () -> Unit, external: (Entry) -> Unit) {
    val pager = rememberPagerState(gallery.position) { gallery.items.size }
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val index = pager.currentPage
    val item = gallery.items[index]
    var controls by remember { mutableStateOf(true) }
    var retry by remember { mutableIntStateOf(0) }
    var scale by remember(index) { mutableFloatStateOf(1f) }
    var offset by remember(index) { mutableStateOf(Offset.Zero) }
    fun reset() { scale = 1f; offset = Offset.Zero }
    BackHandler { if (scale > 1f) reset() else back() }
    LaunchedEffect(pager.settledPage) { gallery.position = pager.settledPage }
    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        HorizontalPager(pager,Modifier.fillMaxSize(), beyondViewportPageCount = 1,
            userScrollEnabled = scale == 1f, key = { gallery.items[it].file.path }) { page ->
            val photo = gallery.items[page]
            var image by remember(photo) { mutableStateOf<Bitmap?>(null) }
            var preview by remember(photo) { mutableStateOf(cachedThumbnail(photo)) }
            var failed by remember(photo) { mutableStateOf(false) }
            var done by remember(photo) { mutableLongStateOf(0L) }
            val active = page == pager.settledPage
            val warm = page == pager.settledPage + 1 &&
                (gallery.volume == null || autoPreview && photo.size in 1L..8L*1024*1024)
            val visible by rememberUpdatedState(active)
            LaunchedEffect(photo,active || warm,retry) {
                if (image != null || (!active && !warm)) return@LaunchedEffect
                if (!active) withTimeoutOrNull(650) { snapshotFlow { visible }.first { it } }
                failed = false
                done = 0
                try {
                    image = withContext(Dispatchers.IO) {
                        loadPicture(context,gallery.volume,photo,false, { preview = it }) { done = it }
                    }
                    failed = image == null
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { failed = true }
            }
            val display = image ?: preview
            BoxWithConstraints(Modifier.fillMaxSize().graphicsLayer { clip = true },contentAlignment = Alignment.Center) {
                val width = constraints.maxWidth.toFloat()
                val height = constraints.maxHeight.toFloat()
                val transform = rememberTransformableState { zoom, pan, _ ->
                    if (page == pager.currentPage) {
                        scale = (scale * zoom).coerceIn(1f,6f)
                        val dx = width*(scale-1)/2
                        val dy = height*(scale-1)/2
                        offset = Offset((offset.x+pan.x).coerceIn(-dx,dx),(offset.y+pan.y).coerceIn(-dy,dy))
                    }
                }
                Box(Modifier.fillMaxSize().transformable(transform,canPan = { scale > 1f })
                    .pointerInput(photo, index) {
                        detectTapGestures(onTap = { controls = !controls },onDoubleTap = { at ->
                            if (scale > 1f) reset() else {
                                scale = 2.5f
                                offset = (Offset(width/2,height/2)-at)*(scale-1)
                            }
                        })
                    },contentAlignment = Alignment.Center) {
                    if (display != null) Image(display.asImageBitmap(),photo.name,
                        Modifier.fillMaxSize().graphicsLayer {
                            if (page == index) {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            }
                        },contentScale = ContentScale.Fit)
                }
                if (image == null && active && !failed) {
                    if (display == null) CircularProgressIndicator(color = Color.White)
                    if (photo.size > 0 && done > 0)
                        LinearProgressIndicator({ (done.toFloat()/photo.size).coerceIn(0f,1f) },
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 64.dp))
                }
                if (failed && active) Column(Modifier.background(Color.Black.copy(alpha=.8f)).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("未能载入大图",color = Color.White)
                    Row {
                        TextButton({ retry++ }) { Text("重试",color = Color.White) }
                        TextButton({ external(photo) }) { Text("用其他应用打开",color = Color.White) }
                    }
                }
            }
        }
        if (controls) CompositionLocalProvider(LocalContentColor provides Color.White) {
            val bar = Modifier.fillMaxWidth().background(Color.Black.copy(alpha=.62f)).padding(4.dp)
            Row(bar.align(Alignment.TopCenter),verticalAlignment=Alignment.CenterVertically) {
                IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack,"返回") }
                Text(item.name,Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis)
                IconButton({ external(item) }) { Icon(Icons.AutoMirrored.Rounded.OpenInNew,"用其他应用打开") }
            }
            Row(bar.align(Alignment.BottomCenter),verticalAlignment=Alignment.CenterVertically,
                horizontalArrangement=Arrangement.SpaceBetween) {
                fun jump(n: Int) { reset(); scope.launch { pager.animateScrollToPage(n) } }
                IconButton({ jump(index-1) },enabled=index>0) { Icon(Icons.Rounded.ChevronLeft,"上一张") }
                Text("${index+1} / ${gallery.items.size}   ·   ${bytes(item.size)}")
                IconButton({ jump(index+1) },enabled=index<gallery.items.lastIndex) {
                    Icon(Icons.Rounded.ChevronRight,"下一张")
                }
            }
        }
    }
}
