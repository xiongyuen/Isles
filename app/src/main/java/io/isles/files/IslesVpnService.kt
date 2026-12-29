package io.isles.files

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.OsConstants
import androidx.core.app.NotificationCompat
import com.easytier.jni.EasyTierJNI
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class NativeState(val profile: MeshConfig? = null, val status: MeshStatus? = null,
                                val handle: Long? = null, val error: String = "",
                                val report: NativeReport = NativeReport()) {
    fun confirmed(cfg: MeshConfig, vpn: MeshVpn?): NativeReport? = report.takeIf { permits(cfg,vpn,null) }

    fun permits(cfg: MeshConfig, vpn: MeshVpn?, target: String?): Boolean =
        cfg === profile && cfg.nativeVpn && error.isEmpty() && handle != null && handle == vpn?.handle &&
            status != null && !status.waitingForPin && status.local.substringBefore('/') in vpn.addresses &&
            (target == null || (target in cfg.targets.values && vpn.covers(target) && status.route(target) != null))
}

internal object NativeMesh {
    private val snapshot = MutableStateFlow(NativeState())
    val state = snapshot.asStateFlow()
    val starts = MutableStateFlow(0)
    private var service: WeakReference<IslesVpnService>? = null
    private var requesting: MeshConfig? = null
    private var stopped: MeshConfig? = null

    @Synchronized fun changed(cfg: MeshConfig?) {
        if (snapshot.value.profile === cfg && cfg != null) return
        requesting = null
        stopped = null
        snapshot.value = NativeState()
        if (cfg?.nativeVpn != true) service?.get()?.stopSelf()
    }

    @Synchronized fun start(context: Context, cfg: MeshConfig) {
        if (!cfg.nativeVpn || cfg !== MeshStore.saved || stopped === cfg || requesting === cfg) return
        try {
            if (VpnService.prepare(context) != null) {
                snapshot.value = NativeState(cfg,error = "请点「启用高性能模式」并确认系统 VPN 授权")
                return
            }
            requesting = cfg
            snapshot.value = NativeState(cfg)
            context.startForegroundService(Intent(context,IslesVpnService::class.java))
        } catch (_: Exception) {
            failed(cfg,"无法启动 VPN 服务，请在前台重新启用高性能模式")
        }
    }

    @Synchronized fun attach(owner: IslesVpnService, cfg: MeshConfig) {
        service = WeakReference(owner)
        requesting = cfg
        starts.value++
    }

    @Synchronized fun update(owner: IslesVpnService, data: NativeState) {
        if (service?.get() === owner && data.profile === MeshStore.saved && requesting === data.profile)
            snapshot.value = data
    }

    @Synchronized fun failed(cfg: MeshConfig, reason: String) {
        if (cfg !== MeshStore.saved) return
        requesting = null
        stopped = cfg
        snapshot.value = NativeState(cfg,error = reason)
    }

    @Synchronized fun detached(owner: IslesVpnService, cfg: MeshConfig?) {
        if (owner !== service?.get()) return
        service = null
        if (cfg != null && requesting === cfg) failed(cfg,"VPN 已断开，请重新启用高性能模式")
    }

    fun status(cfg: MeshConfig): MeshStatus {
        val data = snapshot.value
        if (data.profile === cfg) {
            if (data.error.isNotBlank()) throw MeshFailure(data.error)
            data.status?.let { return it }
        }
        return MeshStatus("",emptyList(),false)
    }

    fun problem(cfg: MeshConfig, vpn: MeshVpn?, target: String?): String? {
        val data = snapshot.value
        if (data.permits(cfg,vpn,target)) return null
        if (data.profile === cfg && data.error.isNotEmpty()) return data.error
        if (data.profile === cfg && data.handle != null && target != null && data.status?.route(target) == null)
            return "还未发现组网设备 $target"
        return "正在建立高性能 VPN，请稍后重试"
    }
}

class IslesVpnService : VpnService() {
    private companion object {
        // All JNI operations, including shutdown, are serialized across Service restarts.
        val engine = Executors.newSingleThreadExecutor()
        const val CHANNEL = "isles-native"
        const val NOTIFICATION = 3407
    }
    @Volatile private var desired: MeshConfig? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cfg = MeshStore.saved
        if (cfg?.nativeVpn != true || !runCatching { prepare(this) == null }.getOrDefault(false)) {
            if (cfg?.nativeVpn == true) NativeMesh.failed(cfg,"VPN 授权失效，请重新启用高性能模式")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (desired === cfg) return START_NOT_STICKY
        try {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"高性能组网",NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
            startForeground(NOTIFICATION,NotificationCompat.Builder(this,CHANNEL)
                .setSmallIcon(R.drawable.isles).setContentTitle("双屿文件 · 高性能组网")
                .setContentText("仅用于双屿文件，打开「异地组网」可暂停")
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).build())
        } catch (_: Exception) {
            NativeMesh.failed(cfg,"系统未允许启动 VPN 前台服务")
            stopSelf(startId)
            return START_NOT_STICKY
        }
        desired = cfg
        NativeMesh.attach(this,cfg)
        engine.execute { serve(cfg,startId) }
        return START_NOT_STICKY
    }

    private fun serve(cfg: MeshConfig, startId: Int) {
        var tun: ParcelFileDescriptor? = null
        var addr = ""
        var handle: Long? = null
        var bindDeadline = 0L
        fun active() = desired === cfg && MeshStore.saved === cfg
        try {
            val seeds = cfg.resolvedTargets()
            if (!active()) return
            val pins = seeds.filterValues { it.isNotEmpty() }
            if (cfg.policy.pins.isNotEmpty() && pins.isEmpty()) throw MeshFailure("无法解析已绑定公钥的入口")
            check(EasyTierJNI.runNetworkInstance(cfg.nativeDocument(seeds)) == 0)
            val diagnostics = NativeDiagnostics(EasyTierJNI::callJsonRpc)
            while (active()) {
                val status = nativeStatus(requireNotNull(EasyTierJNI.collectNetworkInfos(1)),pins)
                val ip = status.local.substringBefore('/')
                if (!active()) return
                if (ip.isNotBlank() && !status.waitingForPin && addr != ip) {
                    if (ip in cfg.targets.values) throw MeshFailure("手机与服务器地址冲突，请修改虚拟地址")
                    if (prepare(this) != null) throw MeshFailure("系统 VPN 授权已撤销")
                    val builder = Builder().setSession("双屿文件 · EasyTier").setMtu(cfg.tuning.mtu)
                        .addAllowedApplication(packageName).addAddress(ip,32)
                        .allowFamily(OsConstants.AF_INET6)
                    // Only exact, explicitly approved virtual destinations. No default route,
                    // DNS interception, advertised remote subnets or traffic from other apps.
                    for (target in cfg.targets.values.distinct()) builder.addRoute(target,32)
                    if (!active()) return
                    val next = builder.establish() ?: throw MeshFailure("VPN 创建失败，请检查系统授权")
                    val previous = tun
                    tun = next
                    try { check(EasyTierJNI.setTunFd(NATIVE_INSTANCE,next.fd) == 0) }
                    finally { previous?.close() }
                    addr = ip
                    handle = null
                    bindDeadline = android.os.SystemClock.elapsedRealtime() + 15_000
                }
                MeshMobile.refreshVpn()
                val vpn = MeshNetwork.vpn.value
                if (tun != null && handle == null) {
                    if (vpn != null && addr in vpn.addresses && cfg.targets.values.all(vpn::covers) && prepare(this) == null)
                        handle = vpn.handle
                    else if (android.os.SystemClock.elapsedRealtime() >= bindDeadline)
                        throw MeshFailure("系统没有为双屿文件配置 VPN 路由，请检查其他 VPN 后重新启用")
                }
                if (handle != null && vpn != null && vpn.handle != handle && vpn.addresses.isNotEmpty())
                    throw MeshFailure("VPN 网络已更换，请重新启用高性能模式")
                val report = if (handle != null && vpn?.handle == handle && !status.waitingForPin)
                    diagnostics.sample(cfg) else NativeReport()
                NativeMesh.update(this,NativeState(cfg,status,handle,report = report))
                Thread.sleep(1000)
            }
        } catch (_: LinkageError) {
            if (active()) NativeMesh.failed(cfg,"原生核心加载失败，请使用 ARM64 手机或切换轻量模式")
        } catch (e: Exception) {
            if (active()) NativeMesh.failed(cfg,(e as? MeshFailure)?.message ?: "原生组网失败，请检查配置、VPN 授权和入口")
        } finally {
            runCatching { EasyTierJNI.retainNetworkInstance(emptyArray()) }
            runCatching { tun?.close() }
            stopSelf(startId)
        }
    }

    override fun onRevoke() {
        desired?.let { NativeMesh.failed(it,"系统已断开 VPN，请重新启用高性能模式") }
        desired = null
        super.onRevoke()
    }
    override fun onDestroy() {
        val cfg = desired
        desired = null
        NativeMesh.detached(this,cfg)
        super.onDestroy()
    }
}
