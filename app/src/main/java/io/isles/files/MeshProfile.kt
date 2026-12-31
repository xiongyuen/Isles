package io.isles.files

import java.io.*
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class MeshPolicy(
    val secure: Boolean = false,
    val privateMode: Boolean = false,
    val pins: Map<String,String> = emptyMap(),
    val groups: Map<String,String> = emptyMap(),
    val identity: ByteArray = if (secure) ByteArray(32).also { SecureRandom().nextBytes(it) } else byteArrayOf()
) {
    init {
        require(identity.size == if (secure) 32 else 0)
        require(secure || pins.isEmpty()) { "已绑定入口公钥，请保持安全模式开启" }
        require(groups.size <= 32 && groups.all { it.key.isNotBlank() && it.key.length <= 128 &&
            it.value.isNotBlank() && it.value.length <= 512 }) { "请同时填写访问组名称和组密钥" }
    }
    fun write(output: DataOutputStream, resolved: Map<String,String> = pins) = with(output) {
        writeByte((if (secure) 1 else 0) + (if (privateMode) 2 else 0))
        write(identity)
        for (map in listOf(resolved,groups)) {
            require(map.size <= 64)
            writeByte(map.size)
            map.forEach { (k,v) -> field(k); field(v) }
        }
    }

    fun bytes(): ByteArray = ByteArrayOutputStream().also { write(DataOutputStream(it)) }.toByteArray()

    companion object {
        fun read(input: DataInputStream, fromImport: Boolean = false): MeshPolicy {
            val flags = input.readUnsignedByte()
            require(flags in 0..3)
            val secure = flags and 1 != 0
            val key = if (!secure) byteArrayOf() else ByteArray(32).also {
                if (fromImport) SecureRandom().nextBytes(it) else input.readFully(it)
            }
            fun pairs() = linkedMapOf<String,String>().apply {
                repeat(input.readUnsignedByte().also { require(it <= 64) }) {
                    require(put(input.field(),input.field()) == null)
                }
            }
            return MeshPolicy(secure,flags and 2 != 0,pairs(),pairs(),key)
        }
    }
}

// Resolve on Android so Private DNS is respected. The endpoint key follows each
// resolved address, even when another entry fails DNS resolution.
internal fun MeshConfig.resolvedTargets(lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }): Map<String,String> {
    val result = linkedMapOf<String,String>()
    for (url in entries) {
        val ips = try { lookup(url.host) } catch (_: UnknownHostException) { emptyList() }
        val key = policy.pins[url.toString()].orEmpty()
        for (addr in ips.filterNot { it.isAnyLocalAddress || it.isMulticastAddress || it.isLinkLocalAddress }.take(6)) {
            val host = if (addr is Inet6Address) "[" + addr.hostAddress + "]" else addr.hostAddress
            val target = url.scheme + "://" + host + ":" + url.port
            val previous = result.put(target,key)
            if (previous != null && previous != key) throw MeshFailure("同一入口绑定了不同公钥，请检查节点配置")
        }
    }
    if (policy.pins.isNotEmpty() && result.values.none { it.isNotEmpty() })
        throw MeshFailure("无法解析已绑定公钥的入口，已停止组网")
    if (result.isEmpty()) throw MeshFailure("无法解析 EasyTier 入口，请检查域名和手机网络")
    return result
}

internal const val MAX_PROFILE_BYTES = 256 * 1024

internal fun parseMeshProfile(executable: File, raw: ByteArray): MeshConfig {
    try {
        require(raw.isNotEmpty() && raw.size <= MAX_PROFILE_BYTES) { "请选择 256 KiB 以内的 EasyTier 配置文件" }
        if (!executable.canExecute()) throw MeshFailure("此设备无法运行内置 EasyTier")
        val child = ProcessBuilder(executable.absolutePath,"--import-profile").start()
        val timeout = thread(isDaemon = true, name = "EasyTier-import") {
            try {
                if (!child.waitFor(10,TimeUnit.SECONDS)) child.destroyForcibly()
            } catch (_: InterruptedException) { }
        }
        try {
            child.outputStream.use { it.write(raw) }
            return DataInputStream(child.inputStream).use { src ->
                when (src.readUnsignedByte()) {
                    0 -> Unit
                    2 -> throw MeshFailure("缺少网络名称或网络密钥，请使用完整的共享密钥配置")
                    3 -> throw MeshFailure("需要 1 到 8 个有效的 TCP 或 UDP 节点入口")
                    4 -> throw MeshFailure("节点公钥无效，或安全模式未开启")
                    5 -> throw MeshFailure("访问组缺少匹配的组密钥，请使用完整配置")
                    6 -> throw MeshFailure("MTU 超出范围，请填写 400 至 1380 的整数")
                    else -> throw MeshFailure("无法识别配置，请使用 EasyTier「编辑为文件」中的 TOML 全文")
                }
                val name = src.field()
                val secret = src.field()
                val seeds = src.field()
                val policy = MeshPolicy.read(src,true)
                val options = src.readUnsignedByte()
                require(options in 0..3)
                val tuning = NativeTuning(options and 1 != 0,options and 2 != 0,src.readUnsignedShort())
                require(src.read() == -1 && child.waitFor() == 0)
                MeshConfig(name,secret,seeds,"","",policy = policy,tuning = tuning)
            }
        } finally {
            timeout.interrupt()
            if (child.isAlive) child.destroyForcibly()
        }
    } finally { raw.fill(0) }
}
