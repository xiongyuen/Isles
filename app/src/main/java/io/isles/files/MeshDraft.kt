package io.isles.files

// Render a fixed set of known TOML labels, never values, private keys or
// comments. Offsets must stay identical to the editable original.
private val profileLabels = Regex(
    """(?m)^[ \t]*(?:\[{1,2}(?:network_identity|secure_mode|peer|flags|acl\.acl_v1\.group(?:\.declares)?)\]{1,2}|(?:network_name|network_secret|peer_public_key|local_private_key|group_name|group_secret|uri|ipv4|dhcp|private_mode|enabled|members|enable_kcp_proxy|use_smoltcp|mtu)[ \t]*=)"""
)

internal fun maskMeshProfile(raw: String): String {
    val result = CharArray(raw.length) { i -> if (raw[i].isWhitespace()) raw[i] else '•' }
    for (match in profileLabels.findAll(raw)) raw.toCharArray(result,match.range.first,
        match.range.first,match.range.last + 1)
    return String(result)
}

// The top action and form footer must apply exactly the same inputs, including
// a freshly imported identity. Mode-only switches must never overwrite a draft.
internal fun meshDraft(name: String, secret: String, peers: String, phone: String, devices: String,
                       policy: MeshPolicy, secure: Boolean, privateMode: Boolean, group: String,
                       groupKey: String, vpnAddress: String? = null, tuning: NativeTuning = NativeTuning()): MeshConfig {
    val groups = when {
        policy.groups.size > 1 -> policy.groups
        group.isBlank() && groupKey.isBlank() -> emptyMap()
        else -> mapOf(group to groupKey)
    }
    val updated = if (policy.secure == secure) MeshPolicy(secure,privateMode,policy.pins,groups,policy.identity)
        else MeshPolicy(secure,privateMode,policy.pins,groups)
    return MeshConfig(name,secret,cleanMeshSeeds(peers),phone,devices,policy = updated,vpnAddress = vpnAddress,tuning = tuning)
}

internal fun MeshConfig.summary(): String = buildString {
    appendLine("网络  " + name)
    appendLine("手机地址  " + phone.ifEmpty { "自动分配" })
    append("安全模式" + if (policy.secure) "开" else "关")
    appendLine("  ·  私有模式" + if (policy.privateMode) "开" else "关")
    appendLine("高性能参数  " + tuning.summary())
    appendLine("入口 " + entries.size + " 个  ·  已绑定公钥 " + policy.pins.size + " 个  ·  访问组 " + policy.groups.size + " 个")
    append(entries.joinToString("\n"))
    if (targets.isNotEmpty()) append("\n关联设备  " + targets.values.distinct().joinToString("、"))
}
