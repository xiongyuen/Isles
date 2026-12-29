package io.isles.files

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn

@Composable
internal fun rememberMeshReading(config: MeshConfig?): State<MeshReading> {
    val owner = LocalLifecycleOwner.current
    val vpn by MeshNetwork.vpn.collectAsState()
    val warning = config?.takeUnless { it.nativeVpn }?.vpnProblem(vpn).orEmpty()
    val live = remember(owner,config,warning) { mutableStateOf(MeshReading(warning = warning)) }
    LaunchedEffect(owner,config,warning) {
        if (config?.enabled != true || config.vpnAddress != null || warning.isNotEmpty()) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                meshReadings().flowOn(Dispatchers.IO).collect { live.value = it }
            } finally {
                // Do not show a pre-sleep direct route on resume.
                live.value = MeshReading()
            }
        }
    }
    return live
}

@Composable
internal fun MeshFolderStatus(vm: BrowserModel, smb: SmbVolume) {
    val settings by MeshStore.changes.collectAsState()
    val cfg = settings?.takeIf { it.enabled } ?: return
    val target = cfg.targets[vm.profile(smb)?.login?.serverHost()] ?: return
    val vpn by MeshNetwork.vpn.collectAsState()
    val reading by rememberMeshReading(cfg)
    val native by NativeMesh.state.collectAsState()
    val device = reading.status?.route(target)
    val starts by MeshNetwork.coreStarts.collectAsState()
    val logins by smb.sessionStarts.collectAsState()
    val problem = cfg.vpnProblem(vpn,target)
    val label = when {
        problem != null -> "检查组网"
        cfg.nativeVpn -> "高性能 · " + (device?.pathLabel ?: "查询中")
        !cfg.embedded -> "外部 VPN"
        device == null -> if (reading.warning.isNotBlank()) "状态不可用" else "查询线路中"
        else -> device.pathLabel
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp,end = 8.dp,top = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("$target  ·  $label",style = MaterialTheme.typography.labelLarge,
                color = if (problem != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            val core = if (cfg.embedded) "轻量启动 $starts 次  ·  " else ""
            val kcp = if (cfg.nativeVpn && cfg.tuning.kcp)
                native.confirmed(cfg,vpn)?.kcpLabel(target)?.plus("  ·  ").orEmpty() else ""
            Text(core + kcp + "SMB 登录 $logins 次",style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(vm::toggleMeshPreviews) { Text(if (vm.meshPreviews) "缩略图开" else "缩略图关") }
        TextButton({ vm.meshSettings = true }) { Text("组网") }
    }
}

@Composable
internal fun MeshPathBadge(device: MeshDevice) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val accent = when {
        device.direct -> if (dark) Color(0xff78dfb9) else Color(0xff00684e)
        device.hops > 1 -> if (dark) Color(0xffffc782) else Color(0xff874800)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(shape = RoundedCornerShape(50),color = accent.copy(alpha = 0.11f),contentColor = accent) {
        Text(device.pathLabel,Modifier.padding(horizontal = 10.dp,vertical = 4.dp),
            style = MaterialTheme.typography.labelMedium,fontWeight = FontWeight.Bold)
    }
}

@Composable
internal fun MeshPasteStatus(vm: BrowserModel, ips: Set<String>, reading: MeshReading) {
    val status = reading.status
    val system = MeshStore.saved?.vpnAddress != null
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (system) "系统 VPN" else "EasyTier",Modifier.weight(1f),style = MaterialTheme.typography.labelLarge)
            Row(Modifier.heightIn(min = 48.dp).toggleable(vm.directPaste,role = Role.Checkbox,
                onValueChange = vm::preferDirectPaste),verticalAlignment = Alignment.CenterVertically) {
                Checkbox(vm.directPaste,onCheckedChange = null)
                Text("直连后再粘贴",Modifier.padding(start = 8.dp),style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (system) Text(reading.warning.ifEmpty {
            "请在官方客户端查看线路。" + if (vm.directPaste) "双屿无法核实直连，取消勾选后才能粘贴。" else ""
        },style = MaterialTheme.typography.bodySmall)
        else ips.forEach { ip ->
            val device = status?.route(ip)
            Row(Modifier.fillMaxWidth().padding(bottom = 4.dp),verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(ip,style = MaterialTheme.typography.bodySmall)
                    if (device != null && device.routeSummary.isNotBlank()) Text(device.routeSummary,
                        style = MaterialTheme.typography.labelSmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (device != null) MeshPathBadge(device) else Text(when {
                    reading.warning.isNotEmpty() -> "状态不可用"
                    status == null -> "正在检查"
                    else -> "未发现设备"
                }, style = MaterialTheme.typography.bodySmall)
            }
        }
        if (vm.directPaste && !system) Text("仅在开始前检查，传输中路径可能变化。",style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
