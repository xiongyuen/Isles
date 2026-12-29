package io.isles.files

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.net.URI
import java.util.Base64

internal const val NATIVE_INSTANCE = "isles-mobile"

internal fun MeshConfig.nativeDocument(seeds: Map<String,String>): String = buildString {
    require(nativeVpn && seeds.isNotEmpty())
    fun quote(text: String) = JsonPrimitive(text).toString().replace("\u007f","\\u007f")
    appendLine("instance_name = \"$NATIVE_INSTANCE\"")
    appendLine("hostname = \"Isles-Android\"")
    appendLine("listeners = []")
    appendLine("dhcp = " + phone.isEmpty())
    if (phone.isNotEmpty()) appendLine("ipv4 = " + quote(phone))
    appendLine("[network_identity]")
    appendLine("network_name = " + quote(name))
    appendLine("network_secret = " + quote(secret))
    for ((url,pin) in seeds) {
        require(URI(url).host !in targets.values) { "入口地址与组网目标冲突" }
        appendLine("[[peer]]")
        appendLine("uri = " + quote(url))
        if (pin.isNotEmpty()) appendLine("peer_public_key = " + quote(pin))
    }
    appendLine("[flags]")
    appendLine("enable_kcp_proxy = " + tuning.kcp)
    appendLine("use_smoltcp = " + tuning.smoltcp)
    appendLine("mtu = " + tuning.mtu)
    appendLine("no_tun = false")
    appendLine("enable_encryption = true")
    appendLine("enable_ipv6 = true")
    appendLine("relay_network_whitelist = \"\"")
    appendLine("disable_p2p = false")
    appendLine("lazy_p2p = false")
    appendLine("disable_tcp_hole_punching = false")
    appendLine("disable_udp_hole_punching = false")
    appendLine("private_mode = " + policy.privateMode)
    if (policy.secure) {
        appendLine("[secure_mode]")
        appendLine("enabled = true")
        appendLine("local_private_key = " + quote(Base64.getEncoder().encodeToString(policy.identity)))
    }
    if (policy.groups.isNotEmpty()) {
        appendLine("[acl.acl_v1.group]")
        appendLine("members = " + policy.groups.keys.joinToString(",","[","]",transform = ::quote))
        for ((group,key) in policy.groups) {
            appendLine("[[acl.acl_v1.group.declares]]")
            appendLine("group_name = " + quote(group))
            appendLine("group_secret = " + quote(key))
        }
    }
}

private fun JsonObject.obj(key: String) = get(key)?.takeIf { it.isJsonObject }?.asJsonObject
private fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
private fun JsonObject.number(key: String) = text(key).toLongOrNull() ?: 0L
private fun JsonObject.rows(key: String) = get(key)?.takeIf { it.isJsonArray }?.asJsonArray
    ?.mapNotNull { it.takeIf { it.isJsonObject }?.asJsonObject }.orEmpty()

private fun JsonObject.ip(): String? {
    val n = obj("address")?.number("addr") ?: return null
    if (n !in 1..0xffffffffL) return null
    return runCatching { virtualIp((3 downTo 0).joinToString(".") { ((n shr (it * 8)) and 255).toString() }) }.getOrNull()
}

private fun JsonObject.nat(key: String): String {
    val names = listOf("Unknown","OpenInternet","NoPAT","FullCone","Restricted","PortRestricted",
        "Symmetric","SymUdpFirewall","SymmetricEasyInc","SymmetricEasyDec")
    return names.getOrNull(number(key).toInt()) ?: "Unknown"
}

private fun seedKey(url: String) = runCatching {
    val uri = URI(url)
    val addr = requireNotNull(uri.host).lowercase()
    val host = if (':' in addr) java.net.InetAddress.getByName(addr).hostAddress else addr
    uri.scheme + "://" + host + ":" + uri.port
}.getOrNull()

private fun JsonObject.publicKey(): String? {
    val value = get("noise_remote_static_pubkey") ?: return null
    if (value.isJsonPrimitive) return value.asString
    if (!value.isJsonArray || value.asJsonArray.size() != 32) return null
    return Base64.getEncoder().encodeToString(ByteArray(32) { value.asJsonArray[it].asInt.toByte() })
}

// Decode only the fields used for routing. Never log the raw JNI response,
// configuration, errors or events, which may contain credentials.
internal fun nativeStatus(raw: String, pins: Map<String,String>): MeshStatus {
    val info = JsonParser.parseString(raw).asJsonObject.obj("map")?.obj(NATIVE_INSTANCE)
        ?: return MeshStatus("",emptyList(),false)
    if (info.text("error_msg").isNotBlank()) throw MeshFailure("原生组网启动失败，请核对配置后重连")
    val me = info.obj("my_node_info") ?: return MeshStatus("",emptyList(),false)
    val local = me.obj("virtual_ipv4")
    val ip = local?.ip()
    val address = if (ip == null) "" else ip + "/" + local.number("network_length").takeIf { it in 1..32 }.let { it ?: 24 }
    val expected = pins.filterValues { it.isNotEmpty() }.mapKeys { requireNotNull(seedKey(it.key)) }
    var verified = expected.isEmpty()
    val connections = mutableMapOf<Long,JsonObject>()
    for (peer in info.rows("peers")) for (conn in peer.rows("conns")) {
        if (conn.text("is_closed") == "true") continue
        val id = peer.number("peer_id")
        connections[id] = conn
        val tunnel = conn.obj("tunnel") ?: continue
        if (conn.text("is_client") != "true" || expected.isEmpty()) continue
        for (key in listOf("remote_addr","resolved_remote_addr")) {
            val uri = tunnel.obj(key)?.text("url") ?: tunnel.text(key)
            val pin = expected[seedKey(uri)] ?: continue
            if (conn.publicKey() != pin) throw MeshFailure("节点公钥不匹配，已阻止文件连接")
            verified = true
        }
    }
    if (!verified) return MeshStatus(address,emptyList(),true)
    val routes = info.rows("routes")
    val names = routes.associate { it.number("peer_id") to it.text("hostname") }
    val devices = routes.mapNotNull { route ->
        val dest = route.obj("ipv4_addr")?.ip() ?: return@mapNotNull null
        val id = route.number("peer_id")
        if (dest == ip || id == me.number("peer_id")) return@mapNotNull null
        val hop = route.number("next_hop_peer_id")
        val link = connections[hop]
        val hops = route.number("cost").toInt()
        val delay = link?.obj("stats")?.number("latency_us") ?: 0L
        MeshDevice(dest,route.text("hostname"),if (hops == 1 && (link == null || hop != id)) 0 else hops,
            route.number("path_latency").toInt(),names[hop].orEmpty(),link?.obj("tunnel")?.text("tunnel_type")?.uppercase().orEmpty(),
            ((delay + 999) / 1000).coerceIn(0,60000).toInt())
    }
    val stun = me.obj("stun_info")
    return MeshStatus(address,devices,false,stun?.nat("udp_nat_type").orEmpty(),stun?.nat("tcp_nat_type").orEmpty())
}
