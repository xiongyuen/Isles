package io.isles.files

import java.io.IOException
import java.net.*

internal class MeshFailure(message: String) : IOException(message)

internal const val MAX_MESH_SEEDS = 8

internal fun cleanMeshSeeds(value: String): String = value.lineSequence()
    .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("\n")

// Preserve blanks and cursor positions while editing. Split a multiline paste
// without replacing the other rows, and refuse overflow instead of truncating.
internal fun editMeshSeed(value: String, index: Int, change: String?): String {
    val rows = value.lines().toMutableList()
    rows.removeAt(index)
    if (change != null) {
        val lines = if ('\r' in change || '\n' in change) cleanMeshSeeds(change).lines() else listOf(change)
        rows.addAll(index,lines)
    }
    require(rows.size <= MAX_MESH_SEEDS) { "最多 8 个入口，本次未添加，请减少后重试" }
    return rows.joinToString("\n")
}

internal fun virtualIp(text: String): String {
    val parts = text.split('.')
    require(parts.size == 4 && parts.all {
        it.length in 1..3 && it.toIntOrNull() in 0..255 && it.toInt().toString() == it
    } && parts[0].toInt() in 1..223 && parts[0] != "127" && !text.startsWith("169.254.")) {
        "请填写完整的设备 IPv4 地址"
    }
    return text
}

// Reject subnet and broadcast addresses, accounting for non-/24 prefixes and /31 links.
internal fun phoneHostValid(value: String): Boolean {
    if (value.isBlank()) return true
    val bits = value.substringAfter('/',"24").toIntOrNull() ?: return false
    if (bits !in 1..31) return false
    val ip = runCatching { virtualIp(value.substringBefore('/')) }.getOrNull() ?: return false
    if (bits == 31) return true
    val number = ip.split('.').fold(0L) { n,b -> (n shl 8) + b.toInt() }
    val mask = 0xffffffffL ushr bits
    val host = number and mask
    return host != 0L && host != mask
}

internal class MeshConfig(val name: String, val secret: String, val peers: String,
                          val local: String, val devices: String, val enabled: Boolean = true,
                          val policy: MeshPolicy = MeshPolicy(), val vpnAddress: String? = null,
                          val highPerformance: Boolean = false,
                          val tuning: NativeTuning = NativeTuning()) {
    val embedded get() = enabled && vpnAddress == null && !highPerformance
    val nativeVpn get() = enabled && highPerformance
    val modeTitle get() = when {
        highPerformance -> "高性能"
        vpnAddress != null -> "外部 VPN"
        else -> "轻量"
    }
    fun mode(enabled: Boolean, vpnAddress: String? = this.vpnAddress) =
        MeshConfig(name,secret,peers,local,devices,enabled,policy,vpnAddress,highPerformance && vpnAddress == null,tuning)
    fun withNativeVpn(useNative: Boolean) =
        MeshConfig(name,secret,peers,local,devices,true,policy,null,useNative,tuning)
    val phone = local.trim().let { if (it.isBlank() || '/' in it) it else "$it/24" }
    val entries = peers.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct().map { seed ->
        val url = try { URI(if ("://" in seed) seed else "tcp://$seed") } catch (_: Exception) { null }
        require(url != null && url.scheme in setOf("tcp","udp") &&
            url.host != null && url.userInfo == null && url.rawPath.orEmpty() in listOf("", "/") &&
            url.rawQuery == null && url.fragment == null && url.port in 1..65535) {
            "节点请按每行一个填写 tcp://主机:端口 或 udp://主机:端口"
        }
        url
    }
    val targets = linkedMapOf<String,String>()
    init {
        require(!highPerformance || vpnAddress == null) { "只能启用一种 VPN" }
        vpnAddress?.let { virtualIp(it) }
        require(name.isNotBlank() && name.length <= 128 && secret.isNotBlank() && secret.length <= 512) {
            "请填写网络名称和网络密钥"
        }
        require(entries.size in 1..MAX_MESH_SEEDS && peers.length <= 2048) { "请填写 1 到 8 个节点入口，总长度不超过 2048 个字符" }
        require(entries.map { it.toString() }.containsAll(policy.pins.keys)) {
            "节点与已导入的公钥不匹配，请重新导入完整配置"
        }
        if (phone.isNotEmpty()) {
            virtualIp(phone.substringBefore('/'))
            require(phone.substringAfter('/').toIntOrNull() in 1..31) { "手机虚拟地址的前缀长度应为 1 到 31" }
            require(phoneHostValid(phone)) { "网络地址或广播地址不能分给手机，请留空自动分配" }
        }
        require(devices.length <= 4096) { "设备列表太长" }
        for (line in devices.lines().map { it.trim() }.filter { it.isNotEmpty() }) {
            val parts = line.split('=').map { virtualIp(it.trim()) }
            require(parts.size <= 2) { "每行只能关联一台设备" }
            val vip = parts.last()
            require(vip != phone.substringBefore('/') && vip != vpnAddress) { "手机和服务器不能使用同一虚拟 IP" }
            for (host in parts) {
                require(targets.put(host,vip).let { it == null || it == vip }) { "同一个地址不能指向不同设备" }
            }
        }
    }

    fun destination(host: String): String? {
        val ip = targets[host] ?: return null
        if (!enabled) {
            if (host == ip) throw MeshFailure("组网已暂停，请在「异地组网」选择组网模式并启用")
            return null
        }
        return ip
    }

    // Only suggest unassigned LAN addresses. An online peer, the phone itself or a
    // different mapping must never become an alias of the selected device.
    fun canLink(host: String, status: MeshStatus): Boolean {
        if (!enabled || host in targets || host == phone.substringBefore('/') ||
            host == status.local.substringBefore('/') || status.devices.any { it.ip == host }) return false
        if (runCatching { virtualIp(host) }.isFailure) return false
        return host.startsWith("10.") || host.startsWith("192.168.") ||
            (host.startsWith("172.") && host.split('.')[1].toInt() in 16..31)
    }

    fun allowDevice(device: MeshDevice, status: MeshStatus, host: String = device.ip): MeshConfig {
        val ip = virtualIp(device.ip)
        require(enabled && ip != status.local.substringBefore('/') &&
            status.devices.any { it.ip == ip && it.name == device.name }) { "设备状态已变化，请重新选择" }
        require(targets[ip] == null || targets[ip] == ip) { "此虚拟地址已关联到其他设备，请先核对访问列表" }
        if (targets[host] == ip) return this
        require(host == ip || canLink(host,status)) { "原地址不可关联，请核对访问列表" }
        val line = if (host == ip) ip else "$host=$ip"
        val updated = devices.lines().filter { it.isNotBlank() && it.trim() != ip } + line
        return MeshConfig(name,secret,peers,local,updated.joinToString("\n"),enabled,policy,vpnAddress,highPerformance,tuning)
    }

    fun resolvedSeeds() = resolvedTargets().keys.joinToString("\n")

    fun transferTargets(source: Login?, destination: Login?): Set<String> {
        if (!enabled) return emptySet()
        return listOfNotNull(source,destination).mapNotNull { targets[it.serverHost()] }.toSet()
    }
}

internal data class MeshDevice(val ip: String, val name: String, val hops: Int, val latency: Int,
                               val nextHop: String = "", val transport: String = "", val linkLatency: Int = 0) {
    val direct get() = hops == 1
    val pathLabel get() = when {
        direct -> "直连"
        hops > 1 -> "中继"
        else -> "路径未知"
    }

    val routeSummary: String get() = buildList {
        if (hops > 1) add(if (nextHop.isBlank()) "$hops 跳" else "经 $nextHop")
        if (transport.isNotBlank()) add(transport)
        if (linkLatency > 0) add((if (hops > 1) "首跳 " else "") + "$linkLatency ms")
        if (latency > 0 && (hops > 1 || linkLatency == 0)) add("路由估计 $latency ms")
    }.joinToString("  ·  ")
}

internal fun natLabel(type: String) = when(type) {
    "OpenInternet" -> "开放"
    "NoPAT" -> "端口不变"
    "FullCone" -> "全锥形"
    "Restricted" -> "地址受限"
    "PortRestricted" -> "端口受限"
    "Symmetric", "SymmetricEasyInc", "SymmetricEasyDec" -> "对称型"
    "SymUdpFirewall" -> "受限"
    else -> "暂无结果"
}

internal data class MeshStatus(val local: String, val devices: List<MeshDevice>,val waitingForPin: Boolean,
                               val udpNat: String = "", val tcpNat: String = "") {
    fun sortedDevices(config: MeshConfig): List<MeshDevice> = devices.sortedWith(
        compareBy<MeshDevice> { config.targets[it.ip] != it.ip }
            .thenBy { it.ip.split('.').fold(0L) { n,part -> (n shl 8) + part.toInt() } }
            .thenBy { it.name }
    )

    fun route(ip: String): MeshDevice? {
        if (local.isBlank() || waitingForPin) return null
        return devices.singleOrNull { it.ip == ip }
    }

    fun directToAll(ips: Set<String>) = ips.isNotEmpty() && ips.all { route(it)?.direct == true }
}

internal fun Login.serverHost(): String? = runCatching {
    val full = if (protocol == Protocol.DAV) davAddress(address) else {
        val smb = address.trim().replace('\\','/')
        if (smb.startsWith("smb://", true)) smb else "smb://" + smb.trimStart('/')
    }
    URI(full.replace(" ","%20")).host
}.getOrNull()
