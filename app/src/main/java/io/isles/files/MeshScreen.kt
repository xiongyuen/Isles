package io.isles.files

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import android.net.VpnService
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MeshScreen(vm: BrowserModel) {
    val saved by MeshStore.changes.collectAsState()
    val vpn by MeshNetwork.vpn.collectAsState()
    var approveVpn by remember { mutableStateOf<MeshConfig?>(null) }
    var name by remember { mutableStateOf(saved?.name.orEmpty()) }
    var secret by remember { mutableStateOf(saved?.secret.orEmpty()) }
    var peers by remember { mutableStateOf(cleanMeshSeeds(saved?.peers.orEmpty())) }
    var phone by remember { mutableStateOf(saved?.local.orEmpty()) }
    var devices by remember { mutableStateOf(saved?.devices.orEmpty()) }
    var policy by remember { mutableStateOf(saved?.policy ?: MeshPolicy(secure = true)) }
    var tuning by remember { mutableStateOf(saved?.tuning ?: NativeTuning()) }
    var tune by remember { mutableStateOf(false) }
    var secure by remember { mutableStateOf(policy.secure) }
    var privateMode by remember { mutableStateOf(policy.privateMode) }
    var group by remember { mutableStateOf(policy.groups.keys.singleOrNull().orEmpty()) }
    var groupKey by remember { mutableStateOf(policy.groups.values.singleOrNull().orEmpty()) }
    var editGroup by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<MeshConfig?>(null) }
    val imported = preview != null
    var notice by remember { mutableStateOf("") }
    var refresh by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<MeshConfig?>(null) }
    var access by remember { mutableStateOf<Pair<MeshDevice,Protocol>?>(null) }
    var message by remember { mutableStateOf(if (MeshStore.unreadable) "无法解密原配置，请重新填写或清除配置" else "") }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val active = saved?.enabled == true
    val context = LocalContext.current
    val high = saved?.nativeVpn == true
    val nativeState by NativeMesh.state.collectAsState()
    val ownVpn = vpn != null && nativeState.handle == vpn?.handle
    val report = saved?.let { nativeState.confirmed(it,vpn) }
    val system = active && saved?.vpnAddress != null
    val candidate = saved?.takeUnless { ownVpn }?.let { vpn?.candidate(it) }
    val conflict = active && !system && !high && saved?.vpnProblem(vpn) != null
    val running = active && !system && !conflict
    // The running profile stays observable even while a replacement is being edited.
    val reading by key(refresh) { rememberMeshReading(saved) }
    val status = reading.status
    val connectionError = reading.warning
    val dirty = imported || tuning != (saved?.tuning ?: NativeTuning()) ||
        secure != policy.secure || privateMode != policy.privateMode ||
        group != policy.groups.keys.singleOrNull().orEmpty() ||
        groupKey != policy.groups.values.singleOrNull().orEmpty() ||
        saved?.let { it.name != name || it.secret != secret || cleanMeshSeeds(it.peers) != peers ||
            it.local != phone || it.devices != devices } ?: (name.isNotEmpty() || secret.isNotEmpty() ||
                peers.isNotEmpty() || phone.isNotEmpty() || devices.isNotEmpty() || group.isNotBlank() || groupKey.isNotEmpty())
    BackHandler { if (!busy) vm.meshSettings = false }

    fun fill(config: MeshConfig?) {
        name = config?.name.orEmpty()
        secret = config?.secret.orEmpty()
        peers = cleanMeshSeeds(config?.peers.orEmpty())
        phone = config?.local.orEmpty()
        devices = config?.devices.orEmpty()
        policy = config?.policy ?: MeshPolicy(secure = true)
        tuning = config?.tuning ?: NativeTuning()
        secure = policy.secure
        privateMode = policy.privateMode
        group = policy.groups.keys.singleOrNull().orEmpty()
        groupKey = policy.groups.values.singleOrNull().orEmpty()
        editGroup = false
        visible = false
    }

    fun applyConfig(config: MeshConfig?, keepDraft: Boolean = false, onSaved: (() -> Unit)? = null) {
        if (busy) return
        if (vm.work != null) {
            message = "文件操作进行中，请完成后重试。当前组网设置没有改变。"
            return
        }
        busy = true
        notice = ""
        scope.launch {
            val old = saved
            try {
                if (config != null || old != null || MeshStore.unreadable)
                    withContext(Dispatchers.IO) { MeshStore.save(config) }
                message = ""
                notice = when {
                    config == null -> "已清除组网配置和草稿，文件连接与同步任务已保留。"
                    !config.enabled -> "已暂停组网。"
                    config.nativeVpn -> "已保存高性能配置。连接状态见下方。"
                    !config.embedded -> "已保存，当前使用外部 VPN。"
                    config.vpnProblem(vpn) != null -> "配置已保存，等待系统 VPN 释放组网地址。"
                    imported && !keepDraft -> "已应用导入配置  ·  " + config.name + "  ·  " + config.entries.size + " 个入口"
                    else -> "已启用内置 EasyTier  ·  " + config.name
                }
                if (!keepDraft) {
                    preview = null
                    fill(config)
                }
                refresh++
            } catch (e: CancellationException) { throw e }
            catch (e: MeshFailure) { message = e.message.orEmpty(); return@launch }
            catch (_: Exception) { message = "无法保存组网信息，请检查手机密钥存储"; return@launch }
            finally { busy = false }
            if (onSaved != null) onSaved() else {
                vm.meshChanged(old,config)
                scroll.scrollTo(0)
            }
        }
    }

    var authorizing by remember { mutableStateOf<MeshConfig?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val cfg = authorizing
        authorizing = null
        if (cfg != null && it.resultCode == android.app.Activity.RESULT_OK && VpnService.prepare(context) == null)
            applyConfig(cfg)
        else message = "未获得 VPN 授权，原配置保持不变。"
    }
    fun activate(cfg: MeshConfig) {
        if (!cfg.nativeVpn) return applyConfig(cfg)
        try {
            val intent = VpnService.prepare(context)
            if (intent == null) applyConfig(cfg)
            else {
                authorizing = cfg
                permission.launch(intent)
            }
        } catch (_: Exception) {
            authorizing = null
            message = "系统未允许申请 VPN 权限，请改用轻量或外部 VPN 模式。"
        }
    }

    fun saveForm(useSystem: Boolean = false, useNative: Boolean = false) {
        try {
            val draft = meshDraft(name,secret,peers,phone,devices,policy,secure,privateMode,group,groupKey,
                if (useSystem) saved?.vpnAddress else null,tuning)
            val next = if (useNative) draft.withNativeVpn(true) else draft
            if (useNative || imported || next.targets.any { it.key != it.value } || (saved != null && dirty) ||
                next.vpnProblem(vpn) != null) pending = next
            else applyConfig(next)
        } catch (e: IllegalArgumentException) { message = e.message ?: "请核对组网配置" }
    }

    fun open(ip: String, kind: Protocol, volume: NetworkVolume?) {
        vm.meshSettings = false
        if (volume != null) {
            vm.navigate(volume.root)
            return
        }
        vm.showLogin(kind)
        vm.loginAddress = ip
    }

    fun choices(ip: String, kind: Protocol): List<NetworkVolume> {
        val config = saved ?: return emptyList()
        val now = status ?: return emptyList()
        return vm.volumes.filter { v ->
            val host = vm.profile(v)?.login?.serverHost()
            v.protocol == kind && host != null && (config.targets[host] == ip || config.canLink(host,now))
        }
    }

    fun choose(d: MeshDevice, kind: Protocol) {
        val config = saved ?: return
        val options = choices(d.ip,kind)
        val known = options.singleOrNull { config.targets[vm.account(it).serverHost()] == d.ip }
        if (known != null && (vm.account(known).serverHost() != d.ip || options.size == 1)) {
            open(d.ip,kind,known)
        } else if (options.isEmpty() && config.targets[d.ip] == d.ip) {
            open(d.ip,kind,null)
        } else {
            access = d to kind
        }
    }

    Scaffold(modifier = Modifier.imePadding(), topBar = {
        TopAppBar(title = {
            Column {
                Text("异地组网")
                if (running) Text(
                    when {
                        reading.time.isNotEmpty() -> "状态更新  " + reading.time
                        connectionError.isNotBlank() -> "读取失败，正在重试"
                        else -> "正在读取状态…"
                    },style = MaterialTheme.typography.labelSmall,color = colors.onSurfaceVariant)
            }
        }, navigationIcon = {
            IconButton({ vm.meshSettings = false }, enabled = !busy) { Icon(Icons.AutoMirrored.Rounded.ArrowBack,"返回") }
        }, actions = {
            if (running) IconButton({ refresh++ },enabled = !busy) {
                Icon(Icons.Rounded.Refresh,"刷新节点状态")
            }
            if (saved != null || dirty || MeshStore.unreadable) TextButton({
                if (vm.work != null) message = "文件操作进行中，暂时无法清除配置。完成后请重试。"
                else remove = true
            },enabled = !busy) { Text("清除配置") }
        })
    }) { insets ->
        Column(Modifier.padding(insets).fillMaxSize().verticalScroll(scroll).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (notice.isNotBlank()) Text(notice,color = colors.primary,style = MaterialTheme.typography.bodyMedium)
            preview?.let { parsed ->
                Surface(color = colors.secondaryContainer,shape = RoundedCornerShape(20.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("已解析，尚未启用",fontWeight = FontWeight.Bold)
                        Text(parsed.summary(),style = MaterialTheme.typography.bodySmall)
                        if (parsed.tuning != tuning) Text("调整后  " + tuning.summary(),fontWeight = FontWeight.Bold)
                        TextButton({ tune = true },enabled = !busy) { Text("高级网络设置") }
                        Text("已读取网络密钥并隐藏。原设备的私钥、固定地址、监听和转发规则不会导入。下方可修改手机地址和设备关联。",
                            style = MaterialTheme.typography.bodySmall)
                        if (devices.isNotBlank()) Text("沿用本页设备关联，应用前请核对。\n$devices",
                            style = MaterialTheme.typography.bodySmall)
                        Button({ saveForm(useNative = true) },Modifier.fillMaxWidth(),enabled = !busy) { Text("应用并启用高性能模式") }
                        OutlinedButton({ saveForm() },Modifier.fillMaxWidth(),enabled = !busy) { Text("应用并启用轻量模式") }
                        TextButton({
                            preview = null
                            fill(saved)
                            notice = "已放弃导入，原配置未更改。"
                        },enabled = !busy) { Text("放弃导入") }
                    }
                }
            }
            Surface(color = colors.primaryContainer,shape = RoundedCornerShape(24.dp)) {
                Column(Modifier.fillMaxWidth().padding(20.dp),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (imported && saved != null) Text("当前配置（尚未切换）",style = MaterialTheme.typography.labelMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Hub,null)
                        Text(saved?.modeTitle ?: "EasyTier",Modifier.padding(start = 10.dp).weight(1f),fontWeight = FontWeight.Bold)
                        Text(when {
                            !active -> if (saved == null) "未配置" else "已暂停"
                            conflict -> "已避让"
                            system -> if (saved?.vpnProblem(vpn) == null) "地址匹配" else "等待连接"
                            high && nativeState.error.isNotBlank() -> "已中断"
                            high && report == null -> "等待 VPN"
                            connectionError.isNotEmpty() -> "等待连接"
                            status?.devices.isNullOrEmpty() -> "正在发现设备"
                            else -> "组网已连接"
                        })
                    }
                    if (!system) saved?.let {
                        Text("已保存网络  " + it.name + "  ·  " + it.entries.size + " 个入口  ·  " +
                            it.policy.groups.size + " 个访问组",style = MaterialTheme.typography.bodySmall)
                    }
                    if (running && !status?.local.isNullOrBlank()) Text("手机虚拟地址  " + status?.local)
                    if (status != null) Text("NAT 探测  ·  UDP " + natLabel(status.udpNat) + "  ·  TCP " + natLabel(status.tcpNat),
                        style = MaterialTheme.typography.bodySmall)
                    if (running && !status?.devices.isNullOrEmpty()) {
                        if (dirty) Text("请先保存下方修改，再打开设备。")
                        else if (saved?.targets.isNullOrEmpty()) Text("尚未关联文件连接。点下方电脑的 SMB 或 WebDAV，选择原来的地址。")
                    }
                    if (system) {
                        Text("已确认手机地址  " + saved?.vpnAddress)
                        Text("内置核心已停止。请在官方 EasyTier 查看直连或中继。VPN 断开时，关联地址会停止访问。",
                            style = MaterialTheme.typography.bodySmall)
                        saved?.targets.orEmpty().values.distinct().forEach { ip ->
                            val routes = saved?.targets.orEmpty().filter { it.value == ip && it.key != ip }.keys
                            val detail = if (routes.isEmpty()) ip else routes.joinToString() + " → " + ip
                            Text(detail + if (saved?.vpnProblem(vpn,ip) == null) "  ·  路由可用" else "  ·  无路由",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (high) {
                        Text("原生 EasyTier 通过系统 VPN 访问已关联设备，仅双屿文件使用。切到后台继续运行，可在此暂停。",style = MaterialTheme.typography.bodySmall)
                        NativeStatusDetails(requireNotNull(saved),vpn,report)
                    } else if (running || saved == null) {
                        Text("启用内置组网后，打开应用即连接，前台保活会使用流量。退到后台且无连接和状态请求约 2 分钟后断开。",
                            style = MaterialTheme.typography.bodySmall)
                    } else if (!active) {
                        Text("内置核心已停止，原局域网地址恢复直连。在外网使用官方客户端，请选择「使用外部 VPN」。",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (conflict) Text(VPN_CONFLICT)
                    if (system) saved?.vpnProblem(vpn)?.let { Text(it,color = colors.error) }
                    val editable = !busy && vm.work == null
                    if (!imported && saved != null) {
                        Text("切换模式",style = MaterialTheme.typography.labelLarge)
                        if (!high || dirty || nativeState.error.isNotEmpty()) Button({ saveForm(useNative = true) },
                            enabled = editable,modifier = Modifier.fillMaxWidth()) { Text("启用高性能模式 · 原生 VPN") }
                        if (saved?.embedded != true || dirty) OutlinedButton({ saveForm() },
                            enabled = editable,modifier = Modifier.fillMaxWidth()) { Text("启用轻量模式 · 无需 VPN") }
                        if (!system || saved?.vpnAddress != candidate) OutlinedButton({
                            when {
                                dirty -> message = "请先保存或放弃本页修改。"
                                ownVpn -> message = "请先暂停高性能模式，再连接官方 EasyTier。"
                                candidate == null -> message = "请先打开官方 EasyTier，检查虚拟地址和分应用范围。"
                                else -> saved?.let { approveVpn = it.mode(true,candidate) }
                            }
                        },enabled = editable,modifier = Modifier.fillMaxWidth()) { Text("使用外部 VPN · 官方客户端") }
                    }
                    if (saved != null) {
                        if (active) OutlinedButton({
                            saved?.let { applyConfig(it.mode(false),keepDraft = true) }
                        },enabled = editable,modifier = Modifier.fillMaxWidth()) { Text("暂停组网，恢复原地址直连") }
                        if (vm.work != null) Text("文件操作进行中，完成后可切换组网。",color = colors.error)
                        if (dirty) Text("暂停只影响当前配置，未保存的修改会保留在本页。",style = MaterialTheme.typography.bodySmall)
                    }
                    if (running) {
                        if (MeshStore.repairedAddress) Text("旧地址为网络地址或广播地址，已改用自动分配。请保存配置。")
                        if (running && connectionError.isBlank() && status?.devices.isNullOrEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (running && connectionError.isNotBlank()) Text(connectionError,color = colors.error)
                    }
                }
            }
            OutlinedButton({ showImport = true },Modifier.fillMaxWidth(),enabled = !busy) {
                Icon(Icons.Rounded.FileOpen,null)
                Spacer(Modifier.width(8.dp))
                Text("从 EasyTier 导入")
            }
            if (!imported) {
                OutlinedButton({ tune = true },Modifier.fillMaxWidth(),enabled = !busy) {
                    Icon(Icons.Rounded.Tune,null)
                    Spacer(Modifier.width(8.dp))
                    Text("高级网络设置")
                }
                if (tuning != (saved?.tuning ?: NativeTuning())) {
                    Text("待保存  " + tuning.summary(),style = MaterialTheme.typography.bodyMedium)
                    Button({ saveForm(useNative = true) },Modifier.fillMaxWidth(),enabled = !busy && vm.work == null) {
                        Text(if (high) "保存并重连高性能模式" else "保存并启用高性能模式")
                    }
                }
            }
            if (running && !status?.devices.isNullOrEmpty()) {
                Text("每秒读取状态。首跳是手机到中继节点的延迟，路由估计由 EasyTier 定期更新。",
                    style = MaterialTheme.typography.bodySmall,color = colors.onSurfaceVariant)
            }
            if (running) status?.sortedDevices(requireNotNull(saved))?.forEach { d ->
                val targets = saved?.targets.orEmpty()
                val aliases = targets.filter { it.value == d.ip && it.key != d.ip }.keys
                Surface(Modifier.fillMaxWidth(),shape = RoundedCornerShape(18.dp),color = colors.surfaceContainer) {
                    Column(Modifier.padding(14.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(d.name.ifBlank { "在线设备" },Modifier.weight(1f),fontWeight = FontWeight.Bold,maxLines = 1)
                            MeshPathBadge(d)
                        }
                        Text(d.ip,style = MaterialTheme.typography.bodySmall)
                        if (d.routeSummary.isNotBlank()) Text(d.routeSummary,
                            style = MaterialTheme.typography.bodySmall,color = colors.onSurfaceVariant)
                        if (report != null && saved?.tuning?.kcp == true && targets[d.ip] == d.ip)
                            Text(report.kcpLabel(d.ip),style = MaterialTheme.typography.bodySmall)
                        Text(when {
                            aliases.isNotEmpty() -> "已关联 " + aliases.joinToString()
                            targets[d.ip] == d.ip -> "仅虚拟地址走 EasyTier"
                            else -> "尚未关联"
                        }, style = MaterialTheme.typography.bodySmall, color = colors.primary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Protocol.entries.forEach { kind ->
                                FilledTonalButton({ choose(d,kind) },
                                    enabled = !busy && !dirty && !vm.managingConnections && vm.work == null) { Text(kind.title) }
                            }
                        }
                    }
                }
            }
            Text("接入已有网络",style = MaterialTheme.typography.titleMedium,fontWeight = FontWeight.Bold)
            Text("使用电脑上 EasyTier 的网络名称和密钥。请勿填写 SMB 账号或穿透平台的登录密码。",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(name,{ name = it },Modifier.fillMaxWidth(),enabled = !busy,
                label = { Text("网络名称") },singleLine = true)
            OutlinedTextField(secret,{ secret = it },Modifier.fillMaxWidth(),enabled = !busy,
                label = { Text("网络密钥") },singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton({ visible = !visible }) {
                        Icon(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,"显示或隐藏密钥")
                    }
                })
            MeshSeedFields(peers,{ peers = it },!busy,policy.pins)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("安全模式",Modifier.weight(1f))
                Switch(secure,{secure = it},enabled = !busy && policy.pins.isEmpty())
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("私有模式",Modifier.weight(1f))
                Switch(privateMode,{privateMode = it},enabled = !busy)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val count = if (policy.groups.size > 1) policy.groups.size else if (group.isNotBlank() && groupKey.isNotBlank()) 1 else 0
                Text(if (count > 0) "访问组  ·  已配置 $count 个" else "访问组（可选）",Modifier.weight(1f))
                if (policy.groups.size <= 1) TextButton({editGroup = !editGroup},enabled = !busy) {
                    Text(if (editGroup) "收起" else "设置")
                }
            }
            if (editGroup) {
                OutlinedTextField(group,{group = it},Modifier.fillMaxWidth(),enabled = !busy,
                    label = { Text("组名称") },singleLine = true)
                OutlinedTextField(groupKey,{groupKey = it},Modifier.fillMaxWidth(),enabled = !busy,
                    label = { Text("组密钥") },singleLine = true,visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
                Text("填写 EasyTier 组管理中分配给本设备的组名称和组密钥。请勿填网络密钥。",style = MaterialTheme.typography.bodySmall)
            }
            OutlinedTextField(phone,{ phone = it },Modifier.fillMaxWidth(),enabled = !busy,singleLine = true,
                label = { Text("手机虚拟 IPv4（留空自动分配）") },placeholder = { Text("例如 10.42.1.20/24") },
                isError = !phoneHostValid(phone.trim()),
                supportingText = { Text(if (!phoneHostValid(phone.trim())) "地址不可用，请留空或填写可用的主机地址"
                    else "与官方客户端同时运行时，请勿共用虚拟 IP。") })
            Text("允许访问的设备",style = MaterialTheme.typography.titleMedium,fontWeight = FontWeight.Bold)
            Text("可在上方设备点 SMB 或 WebDAV 选择已有连接。也可以手填「原地址=虚拟地址」。留空时，文件连接仍走手机当前网络。",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(devices,{ devices = it },Modifier.fillMaxWidth(),minLines = 2,enabled = !busy,
                label = { Text("设备地址，每行一台") },placeholder = { Text("192.168.50.20=10.42.1.4\n10.42.1.5") })
            Text("启用时关联地址只走 EasyTier。其他地址保持原有连接方式。保存后配置在本机加密存储。",
                style = MaterialTheme.typography.bodySmall,color = colors.onSurfaceVariant)
            val preferNative = imported || saved == null || saved?.highPerformance == true
            Button({ saveForm(system && !imported,preferNative) }, Modifier.fillMaxWidth(),enabled = !busy && vm.work == null) {
                Text(when {
                    busy -> "正在保存…"
                    preferNative -> if (high && !dirty) "重新连接高性能模式" else "保存并启用高性能模式"
                    system -> "保存并沿用外部 VPN"
                    active && !dirty && !conflict -> "重新连接"
                    else -> "保存并启用轻量模式"
                })
            }
            if (vm.work != null) Text("请等待当前文件操作完成",color = colors.error)
            if (imported || saved == null) OutlinedButton({ saveForm() },Modifier.fillMaxWidth(),enabled = !busy && vm.work == null) { Text("保存并启用轻量模式") }
            Text("高性能 EasyTier 2.7.1 · 轻量 2.7.2 · LGPL-3.0 · 许可与来源见安装包 assets/licenses",
                style = MaterialTheme.typography.labelSmall,color = colors.onSurfaceVariant)
            Spacer(Modifier.height(24.dp))
        }
    }
    access?.let { (device,kind) ->
        val online = status?.devices?.any { it.ip == device.ip && it.name == device.name } == true
        MeshAccessDialog(vm,device,kind,choices(device.ip,kind),
            online && !dirty && !busy && vm.work == null && !vm.managingConnections,
            dismiss = { access = null }) { selected ->
            val config = saved ?: return@MeshAccessDialog
            val now = status ?: return@MeshAccessDialog
            val host = if (selected == null) device.ip else vm.profile(selected)?.login?.serverHost() ?: return@MeshAccessDialog
            access = null
            try {
                val next = config.allowDevice(device,now,host)
                if (next === config) open(device.ip,kind,selected)
                else applyConfig(next) { open(device.ip,kind,selected) }
            } catch (e: IllegalArgumentException) {
                message = e.message.orEmpty()
                scope.launch { scroll.scrollTo(0) }
            }
        }
    }
    if (tune) MeshTuningDialog(tuning,{ tune = false }) {
        tuning = it
        tune = false
    }
    if (showImport) MeshImportDialog({ showImport = false }) { incoming ->
        // Import is only a draft. Keep existing task mappings visible for confirmation.
        val original = devices
        fill(incoming)
        devices = original
        preview = incoming
        showImport = false
        message = ""
        notice = ""
        scope.launch { scroll.scrollTo(0) }
    }
    if (message.isNotBlank()) AlertDialog(onDismissRequest = { message = "" },
        title = { Text("组网提示") },text = { Text(message) },
        confirmButton = { TextButton({ message = "" }) { Text("知道了") } })
    approveVpn?.let { next ->
        val valid = vpn?.candidate(next) == next.vpnAddress && vpn != null
        AlertDialog(onDismissRequest = { approveVpn = null },
            title = { Text("使用系统 VPN？") },
            text = { Text(if (!valid) "VPN 地址已变更，请重新选择。" else
                "请确认手机地址 ${next.vpnAddress} 属于你信任的官方 EasyTier 网络。双屿只能核对地址和路由。\n\n将停用内置核心，已关联的 SMB、WebDAV 和同步任务（含双向删除）改走此 VPN。下次打开仍沿用这个选择。") },
            confirmButton = { TextButton({
                approveVpn = null
                applyConfig(next,keepDraft = true)
            },enabled = valid && !busy && vm.work == null) { Text("确认使用") } },
            dismissButton = { TextButton({ approveVpn = null }) { Text("取消") } })
    }
    if (remove || pending != null) {
        val clear = remove
        val draftOnly = clear && saved == null && !MeshStore.unreadable
        val config = pending
        val waiting = config?.takeUnless { it.nativeVpn || ownVpn && it.embedded }?.vpnProblem(vpn)
        val cancel = { pending = null; remove = false }
        AlertDialog(onDismissRequest = cancel,
            title = { Text(when {
                draftOnly -> "清空未保存的内容？"
                clear -> "清除组网配置？"
                config?.nativeVpn == true -> "启用高性能模式？"
                config?.embedded == true -> "启用轻量模式？"
                else -> "确认设备及同步路径"
            }) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (draftOnly) Text("将清空本页草稿，不会修改文件连接或同步任务。")
                else if (clear) Text("将停止内置组网，清除密钥、设备关联和草稿。已保存的文件连接与同步任务保留，原地址恢复直接访问。请先暂停涉及虚拟地址的任务。")
                else if (config != null) {
                    if (config.nativeVpn) Text("使用 Android VPN，可能替换现有 VPN。仅双屿文件访问已关联设备时走此隧道。授权后下次打开应用会自动启动。")
                    Text(config.summary(),style = MaterialTheme.typography.bodyMedium)
                    if (config.targets.isNotEmpty()) Text("已关联的账号和同步任务会使用此网络，包括双向删除。请核对以下地址。\n" + config.devices)
                    if (waiting != null) Text(if (config.embedded)
                        "官方或其他系统 VPN 仍占用组网地址。保存后将等待，关闭该 VPN 后内置核心才会自动启动。"
                        else waiting,color = colors.error)
                }
            } },
            confirmButton = { TextButton({ cancel(); if (clear) applyConfig(null) else activate(requireNotNull(config)) }) {
                Text(if (clear) "清除" else if (waiting != null) "保存并等待" else "确认并连接")
            } }, dismissButton = { TextButton(cancel) { Text("取消") } })
    }
}

@Composable
private fun MeshAccessDialog(vm: BrowserModel, device: MeshDevice, kind: Protocol, choices: List<NetworkVolume>,
                             enabled: Boolean, dismiss: () -> Unit, confirm: (NetworkVolume?) -> Unit) {
    var selected by remember(device.ip,kind) { mutableStateOf<NetworkVolume?>(null) }
    var newConnection by remember(device.ip,kind) { mutableStateOf(choices.isEmpty()) }
    val chosen = newConnection || selected != null
    val valid = enabled && (selected == null || selected in choices)
    val host = selected?.let { vm.profile(it)?.login?.serverHost() } ?: device.ip
    val linked = MeshStore.saved?.targets?.get(host) == device.ip
    AlertDialog(onDismissRequest = dismiss, title = { Text("通过 EasyTier 打开 " + kind.title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(device.name.ifBlank { "在线设备" } + "  ·  " + device.ip, fontWeight = FontWeight.Bold)
                Column(Modifier.selectableGroup()) {
                    if (choices.isNotEmpty()) Text("沿用已有连接",style = MaterialTheme.typography.labelLarge)
                    for (v in choices) {
                        val login = vm.account(v)
                        MeshChoice(selected === v,login.address,login.user.ifBlank { "匿名" }) {
                            selected = v
                            newConnection = false
                        }
                    }
                    MeshChoice(newConnection,"新建连接",device.ip) {
                        selected = null
                        newConnection = true
                    }
                }
                Text(when {
                    !valid -> "设备或连接状态已变化，请稍后重新选择。"
                    !chosen -> "请选择这台设备原来的连接，也可以用虚拟地址新建连接。"
                    linked -> "此连接将通过 EasyTier 访问 " + device.ip
                    host == device.ip -> "允许双屿文件通过 EasyTier 访问此虚拟地址，包括该地址已有的同步任务。其他局域网地址仍走原网络。"
                    else -> "请确认 $host 和 " + device.ip + " 是同一台电脑。原地址的 SMB、WebDAV 账号和同步任务（含双向删除）都将改走这台设备。"
                },style = MaterialTheme.typography.bodySmall)
            }
        }, confirmButton = {
            TextButton({ confirm(selected) },enabled = valid && chosen) {
                Text(when { !chosen -> "继续"; linked -> "打开"; host == device.ip -> "允许并继续"; else -> "关联并打开" })
            }
        }, dismissButton = { TextButton(dismiss) { Text("取消") } })
}

@Composable
private fun MeshChoice(checked: Boolean, title: String, subtitle: String, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().selectable(checked,role = Role.RadioButton,onClick = choose)
        .padding(vertical = 10.dp),verticalAlignment = Alignment.CenterVertically) {
        RadioButton(checked,onClick = null)
        Column(Modifier.padding(start = 10.dp)) {
            Text(title,style = MaterialTheme.typography.bodyMedium)
            Text(subtitle,style = MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
