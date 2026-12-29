@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.isles.files

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.*
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun VideoScreen(playback: Playback, host: String?, back: () -> Unit, download: () -> Unit) {
    BackHandler { back() }
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var choice by remember(playback) { mutableIntStateOf(playback.choice) }
    var slow by remember(playback) { mutableStateOf(playback.slow) }
    var settings by remember { mutableStateOf(false) }
    val option = playback.options[choice]
    var failure by remember(choice, slow) { mutableStateOf(false) }
    var controls by remember { mutableStateOf(true) }
    val player = remember(playback, choice, slow) {
        val buffers = DefaultLoadControl.Builder()
            .setBufferDurationsMs(if (slow) 18000 else 6000, if (slow) 60000 else 20000,
                if (slow) 3500 else 800, if (slow) 5500 else 1800)
            .build()
        ExoPlayer.Builder(context).setLoadControl(buffers).build()
    }
    val input = remember(player) { VideoInput(playback.volume,option.entry) }
    var stats by remember(input) { mutableStateOf("测量中") }
    var peak by remember(input) { mutableDoubleStateOf(0.0) }
    LaunchedEffect(input,owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var previous = input.totalBytes
            var last = System.nanoTime()
            stats = playerStats(player,input,-1.0)
            while (true) {
                delay(1000)
                val now = System.nanoTime()
                val total = input.totalBytes
                val speed = (total - previous) * 1e9 / (now - last).coerceAtLeast(1L)
                stats = playerStats(player,input,speed)
                peak = maxOf(peak,speed)
                previous = total
                last = now
            }
        }
    }
    fun savePosition() {
        playback.position = player.currentPosition.coerceAtLeast(0)
        playback.playing = player.playWhenReady
    }
    DisposableEffect(player, owner) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) { failure = true }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player.pause()
        }
        owner.lifecycle.addObserver(observer)
        player.addListener(listener)
        player.setAudioAttributes(AudioAttributes.DEFAULT, true)
        player.setHandleAudioBecomingNoisy(true)
        val factory = DataSource.Factory { RemoteDataSource(input) }
        val source = ProgressiveMediaSource.Factory(factory)
            .createMediaSource(MediaItem.fromUri(Uri.parse("isles://play/video.${option.entry.file.extension}")))
        player.setMediaSource(source, playback.position)
        player.playWhenReady = playback.playing
        player.prepare()
        onDispose {
            savePosition()
            owner.lifecycle.removeObserver(observer)
            player.removeListener(listener)
            player.release()
            input.close()
        }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).safeDrawingPadding()) {
        key(player) {
            AndroidView(factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)
                    setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visible ->
                        controls = visible == android.view.View.VISIBLE
                    })
                    keepScreenOn = true
                }
            }, modifier = Modifier.fillMaxSize(), onRelease = { it.player = null })
        }
        if (failure) Column(Modifier.align(Alignment.Center).background(Color.Black).padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("无法在线播放，请检查网络、视频格式或分段读取支持。", color = Color.White)
            Row {
                TextButton({ failure = false; player.prepare(); player.play() }) { Text("重试", color = Color.White) }
                Button(onClick = download) { Text("完整缓存后打开") }
            }
        }
        if (controls || failure || settings) Column(
            Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .65f)).padding(horizontal = 6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回", tint = Color.White) }
                Text(playback.entry.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = Color.White)
                Box {
                    TextButton({ settings = true }) {
                        Text(option.title + if (slow) " · 弱网" else "", color = Color.White)
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Rounded.Settings, "播放设置", tint = Color.White)
                    }
                    DropdownMenu(settings, { settings = false }) {
                        playback.options.forEachIndexed { i, quality ->
                            DropdownMenuItem({ Text(quality.title + "   " + bytes(quality.entry.size)) }, {
                                savePosition()
                                choice = i
                                playback.choice = i
                                settings = false
                            }, trailingIcon = { if (i == choice) Icon(Icons.Rounded.Check, null) })
                        }
                        if (playback.options.size == 1) Text("此目录暂无低码率副本", Modifier.padding(horizontal = 16.dp),
                            style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider(Modifier.padding(vertical = 8.dp))
                        Text("读取峰值  " + videoRate(peak) + "（约 1 秒平均）",
                            modifier = Modifier.padding(horizontal = 16.dp),style = MaterialTheme.typography.bodySmall)
                        DropdownMenuItem({ Text("弱网模式 · 增加缓冲") }, {
                            savePosition()
                            slow = !slow
                            playback.slow = slow
                            settings = false
                        }, trailingIcon = { if (slow) Icon(Icons.Rounded.Check, null) })
                        DropdownMenuItem({ Text("完整缓存后打开原文件") }, { settings = false; download() })
                    }
                }
            }
            VideoStats(host,stats)
        }
    }
}

@Composable
private fun VideoStats(host: String?, stats: String) {
    val settings by MeshStore.changes.collectAsState()
    val vpn by MeshNetwork.vpn.collectAsState()
    val cfg = settings?.takeIf { it.enabled && host in it.targets }
    val target = cfg?.targets?.get(host)
    val reading by rememberMeshReading(cfg)
    val native by NativeMesh.state.collectAsState()
    val route = when {
        cfg == null || target == null -> if (vpn != null) "手机网络 · VPN" else "手机网络"
        cfg.vpnProblem(vpn,target) != null -> "检查组网"
        cfg.vpnAddress != null -> "外部 VPN"
        else -> cfg.modeTitle + " · " + (reading.status?.route(target)?.pathLabel ?: "查询中")
    }
    val kcp = if (cfg?.nativeVpn == true && cfg.tuning.kcp && target != null)
        native.confirmed(cfg,vpn)?.kcpLabel(target) ?: "KCP 连接未确认" else null
    Text("$route  ·  $stats" + (kcp?.let { "\n目标设备  ·  $it" } ?: ""),
        modifier = Modifier.padding(start = 12.dp,bottom = 8.dp),
        color = Color.White,style = MaterialTheme.typography.bodySmall)
}

private fun playerStats(player: ExoPlayer, input: VideoInput, speed: Double): String {
    val rate = if (speed < 0) "测量中" else videoRate(speed)
    val state = when {
        player.playbackState == Player.STATE_BUFFERING -> "缓冲中"
        player.playbackState == Player.STATE_ENDED -> "已结束"
        !player.playWhenReady -> "已暂停"
        !player.isLoading -> "暂停取流"
        else -> "读取中"
    }
    val need = if (player.duration > 0 && input.length > 0)
        "  ·  平均需 " + videoRate(input.length * 1000.0 / player.duration) else ""
    val channels = input.channels.let { if (it > 1) "  ·  SMB ×$it" else "" }
    return "$state  ·  缓冲 ${player.totalBufferedDuration / 1000} 秒$channels\n读取 $rate$need"
}

internal fun videoRate(perSecond: Double): String =
    if (perSecond >= 1_000_000) String.format(Locale.ROOT,"%.2f MB/s",perSecond / 1_000_000)
    else String.format(Locale.ROOT,"%.0f KB/s",perSecond / 1000)
