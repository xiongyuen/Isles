package io.isles.files

// Snapshot of the application's default VPN, never all networks on the phone.
internal data class VpnRoute(val address: String, val bits: Int, val allowed: Boolean = true) {
    fun contains(ip: String): Boolean {
        fun number(value: String) = value.split('.').fold(0L) { n, b -> (n shl 8) or b.toLong() }
        return (number(address) xor number(ip)) ushr (32 - bits) == 0L
    }
}

internal data class MeshVpn(val handle: Long, val addresses: Set<String>, val routes: Set<VpnRoute>,
                            val mtu: Int? = null) {
    private fun best(ip: String) = routes.filter { it.contains(ip) }
        .maxWithOrNull(compareBy<VpnRoute> { it.bits }.thenBy { !it.allowed })

    // A default route alone is not evidence that the VPN carries EasyTier.
    fun covers(ip: String) = ip !in addresses && best(ip)?.let { it.bits > 0 && it.allowed } == true

    fun conflicts(config: MeshConfig): Boolean {
        val local = config.phone.substringBefore('/')
        return addresses.isEmpty() || local in addresses || (local.isNotEmpty() && covers(local)) ||
            config.targets.values.any { it in addresses || covers(it) }
    }

    fun candidate(config: MeshConfig): String? {
        val local = config.phone.substringBefore('/')
        val phone = if (local in addresses) local else addresses.singleOrNull() ?: return null
        return phone.takeIf { it !in config.targets.values && (config.targets.isEmpty() || config.targets.values.any(::covers)) }
    }
}

internal const val VPN_CONFLICT = "系统 VPN 正在使用组网地址，轻量模式已避让。请在「异地组网」选择「使用外部 VPN」，或关闭官方客户端。"

internal fun MeshConfig.vpnProblem(vpn: MeshVpn?, target: String? = null): String? = when {
    !enabled -> null
    nativeVpn -> NativeMesh.problem(this,vpn,target)
    embedded -> if (vpn?.conflicts(this) == true) VPN_CONFLICT else null
    vpn == null -> "等待系统 VPN，请在官方 EasyTier 中连接，并允许双屿文件使用该 VPN"
    vpnAddress !in vpn.addresses -> "系统 VPN 的手机地址与已确认的 $vpnAddress 不符，请核对官方 EasyTier"
    target != null && !vpn.covers(target) -> "系统 VPN 没有到 $target 的专用路由，请检查官方 EasyTier 的虚拟网段"
    else -> null
}
