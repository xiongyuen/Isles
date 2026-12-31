package io.isles.files

import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal fun DataOutputStream.field(value: String) {
    val bytes = value.toByteArray()
    require(bytes.size < 65536)
    writeShort(bytes.size)
    write(bytes)
}
internal fun DataInputStream.field() = String(ByteArray(readUnsignedShort()).also { readFully(it) }, Charsets.UTF_8)

// The child gets its configuration and two independent capabilities only through stdin.
internal class MeshWorker(binary: File, cfg: MeshConfig, launch: (File) -> Process) : Closeable {
    private val keys = ByteArray(64).also { SecureRandom().nextBytes(it) }
    val process: Process
    val loopback: InetSocketAddress

    init {
        if (!binary.canExecute()) throw MeshFailure("当前安装包或手机架构不支持内置 EasyTier")
        val seeds = cfg.resolvedTargets()
        process = launch(binary)
        val watchdog = thread(isDaemon = true, name = "EasyTier-start") {
            try {
                Thread.sleep(30_000)
                process.destroyForcibly()
            } catch (_: InterruptedException) { /* started */ }
        }
        try {
            val output = DataOutputStream(process.outputStream).apply {
                write(keys)
                field(cfg.name)
                field(cfg.secret)
                field(cfg.phone)
                field(seeds.keys.joinToString("\n"))
                cfg.policy.write(this, seeds.filterValues { it.isNotEmpty() })
                field(MeshMobile.addresses())
                flush()
            }
            val port = meshChildPort(DataInputStream(process.inputStream),output)
            if (port == 0 || !process.isAlive) throw EOFException()
            loopback = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127,0,0,1)),port)
        } catch (_: Exception) {
            process.destroyForcibly()
            throw MeshFailure("EasyTier 核心启动失败，请检查组网参数或重试")
        } finally { watchdog.interrupt() }
    }

    fun handshake(socket: Socket, target: String?, port: Int = 0): DataInputStream {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        socket.soTimeout = 4_000
        output.write(keys,0,32)
        output.flush()
        val proof = ByteArray(32).also { input.readFully(it) }
        if (!MessageDigest.isEqual(proof,keys.copyOfRange(32,64))) throw MeshFailure("EasyTier 本机通道校验失败")
        if (target == null) {
            output.writeByte(2)
            output.field(MeshMobile.addresses())
            output.flush()
        } else {
            socket.soTimeout = 20_000
            output.writeByte(1)
            virtualIp(target).split('.').forEach { output.writeByte(it.toInt()) }
            output.writeShort(port)
            output.flush()
            when (input.readUnsignedByte()) {
                0 -> Unit
                1 -> throw MeshFailure("EasyTier 找不到设备 $target，请检查入口、密钥和设备在线状态")
                2 -> throw MeshFailure("设备 $target 已入网，但端口 $port 不通，请核对访问组、服务和防火墙")
                3 -> throw MeshFailure("不能连接手机自身的虚拟地址")
                4 -> throw MeshFailure("入口公钥不匹配，已停止连接。请核对服务器和最新配置")
                5 -> throw MeshFailure("没有通过公钥验证的入口，请检查节点协议、地址和公钥")
                else -> throw MeshFailure("EasyTier 返回了无效状态")
            }
        }
        return input
    }

    fun status(): MeshStatus = Socket(Proxy.NO_PROXY).use { s ->
        s.connect(loopback,2000)
        val input = handshake(s,null)
        val entry = input.readUnsignedByte()
        if (entry == 4) throw MeshFailure("入口公钥不匹配，已停止文件访问。请检查是否导入了正确的节点配置")
        if (entry != 0 && entry != 5) throw MeshFailure("EasyTier 入口状态异常")
        val local = input.field()
        val udpNat = input.field()
        val tcpNat = input.field()
        val devices = mutableListOf<MeshDevice>()
        while (devices.size < 512) {
            val raw = input.readInt()
            if (raw == 0) break
            val ip = (3 downTo 0).joinToString(".") { ((raw ushr (it*8)) and 255).toString() }
            devices.add(MeshDevice(ip, input.field().filter { !it.isISOControl() }.take(64),input.readInt(),input.readInt(),
                input.field().filter { !it.isISOControl() }.take(64),input.field(),input.readInt()))
        }
        MeshStatus(local,devices,entry == 5,udpNat,tcpNat)
    }

    override fun close() {
        runCatching { process.outputStream.close() }
        if (process.isAlive) process.destroy()
        if (!process.waitFor(400,TimeUnit.MILLISECONDS)) process.destroyForcibly()
    }
}

internal sealed interface MeshPath {
    val target: String
    class Core(val worker: MeshWorker, override val target: String) : MeshPath
    class System(val vpn: MeshVpn, override val target: String) : MeshPath
}

// Invalidate old pooled sockets when their routes change.
internal object MeshNetwork {
    private val live = WeakHashMap<Socket,String>()
    private var config: MeshConfig? = null
    private var binary: File? = null
    private var worker: MeshWorker? = null
    private val startup = Any()
    private var starting: Process? = null
    private val activeVpn = MutableStateFlow<MeshVpn?>(null)
    val vpn = activeVpn.asStateFlow()
    private val starts = MutableStateFlow(0)
    val coreStarts = starts.asStateFlow()
    private var blocked = false
    @Volatile var revision = 0L
        private set

    // A new peer can be linked while other transfers are active. Invalidate
    // only the routes whose sockets have to be closed. Remember removals too.
    private val changedAt = mutableMapOf<String, Long>()
    private var allChangedAt = 0L
    @Synchronized fun routeRevision(host: String?): Long =
        if (host == null) revision else changedAt[host] ?: allChangedAt

    fun watchRoute(host: String?): () -> Boolean {
        val initial = routeRevision(host)
        return { routeRevision(host) == initial }
    }

    private fun routesChanged(hosts: Set<String>, all: Boolean = false) {
        revision++
        if (all || changedAt.size + hosts.size > 4096) {
            changedAt.clear()
            allChangedAt = revision
        } else hosts.forEach { changedAt[it] = revision }
    }

    @Synchronized fun install(settings: MeshConfig?, executable: File?, unavailable: Boolean = false) {
        val old = config
        // Quick linking only adds routes to the current node. Keep its negotiated
        // sessions and DHCP address, but close direct sockets to the new targets.
        val extending = !blocked && !unavailable && binary == executable &&
            old != null && settings != null && old.embedded && settings.embedded &&
            settings.vpnProblem(activeVpn.value) == null &&
            old.policy === settings.policy && old.name == settings.name && old.secret == settings.secret &&
            old.peers == settings.peers && old.phone == settings.phone &&
            settings.targets.size > old.targets.size && settings.targets.entries.containsAll(old.targets.entries)
        val before = old?.targets.orEmpty().keys
        val after = settings?.targets.orEmpty().keys
        val affected = if (extending) after - before else before + after
        routesChanged(affected, all = blocked != unavailable)
        blocked = unavailable
        config = settings
        binary = executable
        live.entries.filter { it.value in affected || blocked }.map { it.key }.forEach { runCatching { it.close() } }
        if (extending) return
        stopWorker()
    }

    private fun stopWorker() {
        starting?.destroyForcibly()
        starting = null
        worker?.close()
        worker = null
    }

    @Synchronized fun updateVpn(next: MeshVpn?) {
        val before = activeVpn.value
        if (before == next) return
        val cfg = config
        if (cfg?.enabled == true) {
            // Adding a route to some other peer should not tear down a healthy
            // SMB session. A replacement Android Network always needs a new bind.
            val switch = cfg.vpnProblem(before) != cfg.vpnProblem(next) ||
                (!cfg.embedded && before?.handle != next?.handle)
            val changed = when {
                switch -> cfg.targets.keys
                cfg.embedded -> emptySet()
                else -> cfg.targets.filterValues { before?.covers(it) != next?.covers(it) }.keys
            }
            if (switch || changed.isNotEmpty()) {
                routesChanged(changed)
                live.entries.filter { it.value in changed }.map { it.key }.forEach { runCatching { it.close() } }
                if (switch) stopWorker()
            }
        }
        activeVpn.value = next
    }

    // DNS and the worker handshake can take seconds. Pause and VPN handoff
    // must be able to invalidate a pending start while they are in progress.
    private fun current(expected: MeshConfig? = null): MeshWorker = synchronized(startup) {
        fun checked(): MeshConfig {
            val cfg = config ?: throw MeshFailure("请先启用 EasyTier")
            if (blocked || !cfg.embedded || expected != null && cfg !== expected)
                throw MeshFailure("内置 EasyTier 已停用或配置已变更")
            cfg.vpnProblem(activeVpn.value)?.let { throw MeshFailure(it) }
            return cfg
        }
        val (cfg,exe,generation) = synchronized(this) {
            val settings = checked()
            worker?.takeIf { it.process.isAlive }?.let { return it }
            Triple(settings,requireNotNull(binary),revision)
        }
        try {
            val ready = MeshWorker(exe,cfg) { file ->
                synchronized(this) {
                    if (generation != revision) throw MeshFailure("组网设置已更改")
                    try { ProcessBuilder(file.absolutePath).start().also { starting = it } }
                    catch (_: IOException) { throw MeshFailure("手机未允许启动 EasyTier 核心") }
                }
            }
            synchronized(this) {
                if (generation != revision) {
                    ready.close()
                    throw MeshFailure("组网设置已更改")
                }
                worker = ready
                starts.value++
                ready
            }
        } finally { synchronized(this) { starting = null } }
    }
    fun status(): MeshStatus {
        MeshMobile.refreshVpn()
        synchronized(this) { config?.takeIf { it.nativeVpn && !blocked } }?.let { return NativeMesh.status(it) }
        return current().status()
    }

    fun keepAlive(expected: MeshConfig) {
        MeshMobile.refreshVpn()
        synchronized(this) {
            if (blocked || config !== expected || !expected.embedded || expected.vpnProblem(activeVpn.value) != null) return
        }
        current(expected).status()
    }

    @Synchronized fun embeddedRoute(host: String): Long? {
        val settings = config ?: return null
        if (blocked || !settings.embedded) return null
        val target = settings.destination(host) ?: return null
        return routeRevision(host).takeIf { settings.vpnProblem(activeVpn.value,target) == null }
    }

    @Synchronized fun parallelRoute(host: String): Long? {
        val cfg = config ?: return null
        if (blocked || !cfg.enabled) return null
        val target = cfg.destination(host) ?: return null
        return routeRevision(host).takeIf { cfg.vpnProblem(activeVpn.value,target) == null }
    }

    private fun awaitNative(host: String) {
        val cfg = synchronized(this) { config?.takeIf { it.nativeVpn && host in it.targets && !blocked } } ?: return
        val target = cfg.targets.getValue(host)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
        while (true) {
            synchronized(this) { if (config !== cfg) throw MeshFailure("组网配置已更改") }
            val problem = cfg.vpnProblem(activeVpn.value,target) ?: return
            if (NativeMesh.state.value.error.isNotEmpty() || System.nanoTime() >= end) throw MeshFailure(problem)
            Thread.sleep(120)
            MeshMobile.refreshVpn()
        }
    }

    fun socketFor(host: String, socket: Socket): MeshPath? {
        MeshMobile.refreshVpn()
        awaitNative(host)
        val (cfg,ip) = synchronized(this) {
            if (blocked) throw MeshFailure("异地组网设置无法解密，请先检查组网配置")
            live[socket] = host
            val settings = config ?: return null
            val target = settings.destination(host) ?: return null
            val network = activeVpn.value
            settings.vpnProblem(network,target)?.let { throw MeshFailure(it) }
            if (!settings.embedded) return MeshPath.System(requireNotNull(network),target)
            settings to target
        }
        return MeshPath.Core(current(cfg),ip)
    }
}

internal class FileSocket(private val host: String) : Socket(Proxy.NO_PROXY) {
    override fun connect(endpoint: SocketAddress, timeout: Int) {
        try {
            val path = MeshNetwork.socketFor(host,this)
            if (path == null) return super.connect(endpoint,timeout)
            val port = (endpoint as InetSocketAddress).port
            if (path is MeshPath.System) {
                MeshMobile.bindVpn(path.vpn,this)
                try { super.connect(InetSocketAddress(path.target,port),timeout) }
                catch (_: IOException) { throw MeshFailure("系统 VPN 无法连接 ${path.target}:$port，请检查组网状态和服务器") }
                return
            }
            val worker = (path as MeshPath.Core).worker
            val previous = soTimeout
            try {
                super.connect(worker.loopback,2000)
                worker.handshake(this,path.target,port)
            } catch (e: MeshFailure) { throw e }
            catch (_: IOException) { throw MeshFailure("EasyTier 通道已断开，请重试") }
            soTimeout = previous
        } catch (e: Exception) {
            runCatching { close() }
            throw e
        }
    }
}

internal class FileSockets(private val host: String) : SocketFactory() {
    override fun createSocket(): Socket = FileSocket(host)
    private fun open(dest: InetSocketAddress, local: InetSocketAddress? = null) = createSocket().apply {
        if (local != null) bind(local)
        connect(dest,10_000)
    }
    override fun createSocket(h: String, p: Int) = open(InetSocketAddress(h,p))
    override fun createSocket(h: InetAddress,p: Int) = open(InetSocketAddress(h,p))
    override fun createSocket(h: String,p: Int,local: InetAddress,lp: Int) = open(InetSocketAddress(h,p),InetSocketAddress(local,lp))
    override fun createSocket(h: InetAddress,p: Int,local: InetAddress,lp: Int) = open(InetSocketAddress(h,p),InetSocketAddress(local,lp))
}
