package io.isles.files

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType

@Composable
fun BrowserDialogs(vm: BrowserModel) {
    val dismiss = { vm.dialog = null }
    vm.work?.let { w ->
        AlertDialog(onDismissRequest = {}, title = { Text("正在${w.title} · ${w.index} / ${w.count}") },
            text = { Column {
                val p = w.progress
                Text(p?.file ?: w.name, maxLines = 3)
                val bar = Modifier.padding(top = 16.dp).fillMaxWidth()
                if (p == null) LinearProgressIndicator(bar)
                else {
                    LinearProgressIndicator({ if (p.total == 0L) 1f else p.done.toFloat() / p.total }, bar)
                    Text("${p.step.title} · ${bytes(p.done)} / ${bytes(p.total)}", Modifier.padding(top = 10.dp),
                        style = MaterialTheme.typography.bodyMedium)
                    if (p.speed > 0 && p.done < p.total)
                        Text("${bytes(p.speed)}/秒 · 本阶段约剩 ${(p.total - p.done) / p.speed + 1} 秒",
                            style = MaterialTheme.typography.bodySmall)
                }
                if (vm.remote(vm.current.dir) != null && w.title == "复制")
                    Text("中断上传可能会在服务器留下不完整的文件。", Modifier.padding(top = 12.dp))
                if (w.title == "移动" && (vm.remote(vm.current.dir) is SmbVolume ||
                        vm.clip?.files?.firstOrNull()?.let(vm::remote) is SmbVolume))
                    Text("跨共享或设备移动时，会先校验副本再移除原件。", Modifier.padding(top = 12.dp))
            } },
            confirmButton = { if (w.canStop) TextButton(vm::cancel) { Text("停止") } })
        return
    }
    when (val kind = vm.dialog) {
        Dialog.CONNECT -> Connection(vm)
        Dialog.DISPLAY -> AlertDialog(onDismissRequest = dismiss, title = { Text("排序与显示") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) {
                Order.entries.forEach { by ->
                    Row(Modifier.fillMaxWidth().clickable { vm.sort(by) }.height(46.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(vm.order == by, null)
                        Text(by.label, Modifier.padding(start = 14.dp))
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = 6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(!vm.descending, { vm.sort(reverse = false) }, { Text("升序 ↑") })
                    FilterChip(vm.descending, { vm.sort(reverse = true) }, { Text("降序 ↓") })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("显示隐藏文件", Modifier.weight(1f))
                    Switch(vm.hidden, { vm.sort(showHidden = it) })
                }
            } }, confirmButton = { TextButton(dismiss) { Text("完成") } })
        Dialog.DELETE -> {
            val smb = vm.remote(vm.current.dir) as? SmbVolume
            val targets = remember { topLevelSelection(vm.selected) }
            val selected = remember { vm.selectedEntries() }
            val frozen by produceState<Result<Map<java.io.File,BrowserModel.DeletePlan>>?>(null) {
                value = runCatching { vm.prepareDelete(targets,selected,smb) }
            }
            val warning = if (smb == null) "将删除所选项目及文件夹中的全部内容，无法撤销。"
                else "将从 SMB 服务器永久删除所选原件及文件夹中的全部内容，其他设备也会失去这些文件。此操作无法撤销。"
            val paths = targets.joinToString("\n", limit = 20, truncated = "…") { file ->
                if (smb == null) file.relativeTo(vm.current.dir).path
                else smb.title + "/" + file.relativeTo(smb.root).path
            }
            AlertDialog(onDismissRequest = dismiss, title = {
                Text(if (smb != null) "删除服务器上的 ${targets.size} 项？" else "永久删除 ${targets.size} 项？")
            }, text = { Text("$warning\n\n$paths" + when {
                frozen == null -> "\n正在核对所选项目…"
                frozen?.isFailure == true -> "\n项目已变化或无法读取，请刷新后重新选择"
                else -> ""
            }, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = {
                    TextButton({ dismiss(); vm.remove(targets,selected,smb,frozen!!.getOrThrow()) },
                        enabled = frozen?.isSuccess == true && targets.isNotEmpty() && vm.editableSelection()) {
                        Text("永久删除", color = MaterialTheme.colorScheme.error)
                    }
                }, dismissButton = { TextButton(dismiss) { Text("取消") } })
        }
        Dialog.FILE, Dialog.FOLDER, Dialog.RENAME -> {
            val original = if (kind == Dialog.RENAME) vm.selected.singleOrNull()?.name.orEmpty() else ""
            var name by remember(kind) { mutableStateOf(original) }
            AlertDialog(onDismissRequest = dismiss,
                title = { Text(when (kind) {
                    Dialog.FILE -> "新建文件"
                    Dialog.FOLDER -> "新建文件夹"
                    else -> "重命名"
                }) },
                text = { Column {
                    (vm.remote(vm.current.dir) as? SmbVolume)?.let { smb ->
                        val dir = if (kind == Dialog.RENAME) vm.selected.singleOrNull()?.parentFile else vm.current.dir
                        Text(smb.title + "/" + (dir ?: vm.current.dir).relativeTo(smb.root).path,
                            Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    OutlinedTextField(name, { name = it }, label = { Text("名称") }, singleLine = true)
                } },
                confirmButton = { TextButton({ dismiss(); vm.save(kind, name) },
                    enabled = name.isNotBlank() && name != original) { Text("确定") } },
                dismissButton = { TextButton(dismiss) { Text("取消") } })
        }
        Dialog.DETAILS, Dialog.ISSUES -> {
            val selected = vm.current.items.filter { it.file in vm.selected }
            val parent = vm.selected.singleOrNull()?.parentFile ?: vm.current.dir
            val volume = vm.remote(parent)
            val path = if (volume == null) parent.path else volume.title + "/" + parent.relativeTo(volume.root).path
            val details = buildString {
                appendLine("位置  $path")
                appendLine("文件夹  ${selected.count { it.folder }} 个")
                appendLine("文件  ${selected.count { !it.folder }} 个")
                appendLine("文件合计  ${bytes(selected.sumOf { if (it.folder || it.size < 0) 0L else it.size })}（不含目录内容和未知大小）")
                selected.take(20).forEach { appendLine(it.name) }
            }
            AlertDialog(onDismissRequest = dismiss, title = { Text(if (kind == Dialog.DETAILS) "项目详情" else "部分操作未完成") },
                text = { Text(if (kind == Dialog.DETAILS) details else vm.issues,
                    Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(dismiss) { Text("知道了") } })
        }
        null -> Unit
    }
}

@Composable
private fun Connection(vm: BrowserModel) {
    val protocol = vm.protocol
    var address by remember { mutableStateOf(vm.loginAddress) }
    var user by remember { mutableStateOf(vm.loginUser) }
    var password by remember { mutableStateOf("") }
    var persist by remember { mutableStateOf(true) }
    var allowHttp by remember(address) { mutableStateOf(false) }
    val endpoint = if (protocol == Protocol.DAV) davAddress(address) else address.trim()
    val plain = protocol == Protocol.DAV && endpoint.startsWith("http:", true)
    val enabled = !vm.connecting && !vm.managingConnections
    AlertDialog(vm::dismissConnection, properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("连接 ${protocol.title}") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(protocol.example, style = MaterialTheme.typography.bodyMedium)
            OutlinedTextField(address, { address = it; vm.connectionError = null }, label = { Text("服务器地址") },
                enabled = enabled, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            val mesh = MeshStore.saved
            val host = Login(protocol,address,"","").serverHost()
            val vip = mesh?.targets?.get(host)
            if (mesh != null && vip != null) {
                val vpn by MeshNetwork.vpn.collectAsState()
                Text(mesh.vpnProblem(vpn,vip) ?: when {
                    mesh.enabled && !mesh.embedded -> "通过" + mesh.modeTitle + "模式访问 " + vip
                    mesh.enabled -> "通过 EasyTier 访问 $vip"
                    host == vip -> "请先启用异地组网"
                    else -> "组网已暂停，将在当前网络直接连接"
                }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            } else if (mesh?.enabled == true && !host.isNullOrBlank()) {
                Text("此地址未关联 EasyTier，将走手机当前网络。异地访问请先在「异地组网」中选择设备。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (protocol == Protocol.DAV && endpoint.isNotEmpty() && endpoint != address.trim() && '@' !in endpoint)
                Text("将连接 $endpoint", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            OutlinedTextField(user, { user = it }, label = { Text("用户名（留空匿名）") }, enabled = enabled, singleLine = true)
            OutlinedTextField(password, { password = it }, label = { Text("密码") }, enabled = enabled, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            if (plain) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(allowHttp, { allowHttp = it }, enabled = enabled)
                Text("HTTP 会明文传输凭据和文件。我确认仅在可信网络使用。", color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(persist, { persist = it }, enabled = enabled)
                Text("保存此连接", fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
            }
            Text(if (persist) "登录成功后，在本机加密保存地址、账号和密码。重启后可从侧栏打开。"
                else "仅本次使用。不会更新已保存的连接，已有同步任务仍保留登录信息。",
                style = MaterialTheme.typography.bodySmall)
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            vm.connectionError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = {
            Button({ vm.connect(endpoint, user.trim(), password, persist) },
                enabled = enabled && address.isNotBlank() && (!plain || allowHttp)) { Text("连接") }
        }, dismissButton = { TextButton(vm::dismissConnection) { Text("取消") } })
}
