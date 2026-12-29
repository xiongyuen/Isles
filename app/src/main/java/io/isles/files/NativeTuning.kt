package io.isles.files

import com.google.gson.JsonObject
import com.google.gson.JsonParser

// Keep transport settings separate from the cryptographic identity and the
// lightweight worker. Defaults match versions which didn't persist them.
internal data class NativeTuning(
    val kcp: Boolean = false,
    val smoltcp: Boolean = false,
    val mtu: Int = DEFAULT_MTU
) {
    init { require(mtu in MTU_RANGE) { "MTU 应在 400 至 1380 之间" } }
    fun summary() = "KCP ${if (kcp) "开" else "关"}  ·  smoltcp ${if (smoltcp) "开" else "关"}  ·  MTU $mtu"

    companion object {
        const val DEFAULT_MTU = 1380
        val MTU_RANGE = 400..1380
    }
}

// Only retain these three fields and counts for the approved destinations.
// GetConfig may also contain credentials. Do not store/log the RPC response or errors.
internal data class NativeReport(
    val core: NativeTuning? = null,
    val connected: Map<String,Int>? = null
) {
    fun kcpLabel(target: String? = null): String {
        val active = connected ?: return "KCP 连接未确认"
        val count = if (target == null) active.values.sum() else active[target] ?: 0
        return if (count > 0) "KCP 已连接 ×$count" else "未检测到 KCP 连接"
    }
}

private const val SELECT_INSTANCE = """{"instance":{"instance_selector":{"name":"$NATIVE_INSTANCE"}}}"""

// All calls run on the same engine thread as startup and teardown. Missing
// diagnostics on an older JNI library must never interrupt a transfer.
internal class NativeDiagnostics(private val rpc: (String,String,String,String) -> String?) {
    private var core: NativeTuning? = null
    private var attempts = 0

    fun sample(cfg: MeshConfig): NativeReport {
        if (core == null && attempts < 3) {
            attempts++
            core = query("api.config.ConfigRpcService","GetConfig","") { reply ->
                val flags = reply.getAsJsonObject("config") ?: return@query null
                val kcp = flags.get("enable_kcp_proxy")?.asString?.toBooleanStrictOrNull() ?: return@query null
                val smol = flags.get("use_smoltcp")?.asString?.toBooleanStrictOrNull() ?: return@query null
                val mtu = flags.get("mtu")?.asString?.toIntOrNull() ?: return@query null
                NativeTuning(kcp,smol,mtu)
            }
        }
        val counts = if (!cfg.tuning.kcp || cfg.targets.isEmpty()) null else
            query("api.instance.TcpProxyRpcService","ListTcpProxyEntry","kcp_src") { reply ->
                val entries = reply.getAsJsonArray("entries") ?: return@query if (reply.size() == 0)
                    emptyMap<String,Int>() else null
                val targets = cfg.targets.values.toSet()
                val live = mutableMapOf<String,Int>()
                for (item in entries) {
                    val entry = item.asJsonObject
                    if (entry.get("state")?.asString !in listOf("Connected","3") ||
                        entry.get("transport_type")?.asString !in listOf("KCP","1")) continue
                    val dst = entry.getAsJsonObject("dst") ?: continue
                    val n = dst.getAsJsonObject("ipv4")?.get("addr")?.asLong ?: continue
                    if (n !in 1..0xffffffffL) continue
                    val ip = (3 downTo 0).joinToString(".") { ((n shr (8 * it)) and 255).toString() }
                    if (ip in targets) live[ip] = (live[ip] ?: 0) + 1
                }
                live
            }
        return NativeReport(core,counts)
    }

    private fun <T> query(service: String, method: String, domain: String, read: (JsonObject) -> T?): T? {
        return try {
            val raw = rpc(service,method,domain,SELECT_INSTANCE) ?: return null
            read(JsonParser.parseString(raw).asJsonObject)
        } catch (_: Exception) { null }
          catch (_: LinkageError) { null }
    }
}
