package io.isles.files

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun MeshTuningDialog(initial: NativeTuning, dismiss: () -> Unit, apply: (NativeTuning) -> Unit) {
    var kcp by remember { mutableStateOf(initial.kcp) }
    var smol by remember { mutableStateOf(initial.smoltcp) }
    var mtu by remember { mutableStateOf(initial.mtu.toString()) }
    val value = mtu.toIntOrNull()
    val valid = value != null && value in NativeTuning.MTU_RANGE
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("高级网络设置") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("只用于高性能模式。保存并重新连接后生效。")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("KCP 代理",Modifier.weight(1f),fontWeight = FontWeight.Medium)
                    Switch(kcp,{ kcp = it })
                }
                Text("可在丢包时尝试开启。能否使用取决于对端和线路。",style = MaterialTheme.typography.bodySmall)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("用户态网络栈（smoltcp）",Modifier.weight(1f),fontWeight = FontWeight.Medium)
                    Switch(smol,{ smol = it })
                }
                Text("控制 EasyTier 的代理网络栈。可单独开关，方便对比。",style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(mtu,{ next ->
                    if (next.length <= 5 && next.all { it in '0'..'9' }) mtu = next
                },Modifier.fillMaxWidth(),singleLine = true,isError = !valid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    label = { Text("MTU（字节）") },
                    supportingText = { Text("400 至 1380，同时用于核心和手机 VPN") })
                OutlinedButton({ kcp = true; smol = true; mtu = "1360" },Modifier.fillMaxWidth()) {
                    Text("启用 KCP 和 smoltcp，MTU 1360")
                }
                TextButton({ kcp = false; smol = false; mtu = NativeTuning.DEFAULT_MTU.toString() }) {
                    Text("恢复默认参数")
                }
            }
        },
        confirmButton = {
            TextButton({ apply(NativeTuning(kcp,smol,requireNotNull(value))) },enabled = valid) { Text("使用这些参数") }
        },
        dismissButton = { TextButton(dismiss) { Text("取消") } }
    )
}

@Composable
internal fun NativeStatusDetails(cfg: MeshConfig, vpn: MeshVpn?, report: NativeReport?) {
    val style = MaterialTheme.typography.bodySmall
    val core = report?.core
    Text("已保存  " + cfg.tuning.summary(),style = style)
    if (report == null) return
    Text("核心回读  " + (core?.summary() ?: "暂未确认"),style = style)
    Text("系统 VPN MTU  " + (vpn?.mtu?.toString() ?: "系统未报告"),style = style)
    if (core != null && core != cfg.tuning || vpn?.mtu != null && vpn.mtu != cfg.tuning.mtu)
        Text("运行参数与保存值不一致，请重新连接后核对。",style = style,color = MaterialTheme.colorScheme.error)
    if (cfg.tuning.kcp && cfg.targets.isNotEmpty())
        Text("关联设备  " + report.kcpLabel(),style = style,fontWeight = FontWeight.Medium)
}
