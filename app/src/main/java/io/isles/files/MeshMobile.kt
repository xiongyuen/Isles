package io.isles.files

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import java.io.*
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Use only the current default network. Never enumerate inactive Wi-Fi,
// cellular or VPN interfaces or expose the network credentials to DNS.
internal object MeshMobile {
    private var connectivity: ConnectivityManager? = null
    fun init(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        connectivity = cm
        val changes = Executors.newSingleThreadExecutor()
        // Callbacks only signal a change. Serialize snapshots off the callback thread.
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = changes.execute { refreshVpn() }
                override fun onLost(network: Network) = changes.execute { refreshVpn() }
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                    changes.execute { refreshVpn() }
                override fun onLinkPropertiesChanged(network: Network, links: LinkProperties) =
                    changes.execute { refreshVpn() }
            })
        }
        refreshVpn()
    }

    private fun snapshot(cm: ConnectivityManager, network: Network): MeshVpn? {
        val caps = cm.getNetworkCapabilities(network) ?: return MeshVpn(network.networkHandle,emptySet(),emptySet())
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return null
        val links = cm.getLinkProperties(network)
        val addresses = links?.linkAddresses.orEmpty().mapNotNull {
            (it.address as? Inet4Address)?.hostAddress?.takeIf { ip -> runCatching { virtualIp(ip) }.isSuccess }
        }.toSet()
        val routes = links?.routes.orEmpty().mapNotNull { route ->
            val prefix = route.destination
            val ip = (prefix.address as? Inet4Address)?.hostAddress ?: return@mapNotNull null
            VpnRoute(ip,prefix.prefixLength,Build.VERSION.SDK_INT < 33 || route.type == RouteInfo.RTN_UNICAST)
        }.toSet()
        val mtu = if (Build.VERSION.SDK_INT >= 29) links?.mtu?.takeIf { it > 0 } else null
        return MeshVpn(network.networkHandle,addresses,routes,mtu)
    }

    @Synchronized fun refreshVpn() {
        val cm = connectivity ?: return
        val vpn = try { cm.activeNetwork?.let { snapshot(cm,it) } }
            catch (_: Exception) { MeshVpn(-1,emptySet(),emptySet()) }
        MeshNetwork.updateVpn(vpn)
    }

    fun bindVpn(expected: MeshVpn, socket: Socket) {
        try {
            val cm = requireNotNull(connectivity)
            val network = requireNotNull(cm.activeNetwork)
            check(snapshot(cm,network) == expected)
            network.bindSocket(socket)
        } catch (_: Exception) {
            throw MeshFailure("无法绑定已确认的 VPN，请检查异地组网状态")
        }
    }

    fun addresses(): String = runCatching {
        val cm = connectivity ?: return ""
        val network = cm.activeNetwork ?: return ""
        val links = cm.getLinkProperties(network) ?: return ""
        links.linkAddresses.map { it.address }
            .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress || it.isAnyLocalAddress || it.isMulticastAddress }
            .mapNotNull { it.hostAddress?.substringBefore('%') }.distinct().sorted().take(16).joinToString("\n")
    }.getOrDefault("")

    fun resolve(kind: Int, query: ByteArray): ByteArray {
        if (connectivity == null) return byteArrayOf()
        return when {
            kind == 1 -> {
                val host = query.toString(Charsets.UTF_8)
                require(host.length in 1..254 && host.all { it.isLetterOrDigit() || it in ".-_" })
                InetAddress.getAllByName(host).take(24).mapNotNull { it.hostAddress?.substringBefore('%') }
                    .joinToString("\n").toByteArray()
            }
            kind == 2 && Build.VERSION.SDK_INT >= 29 -> dnsRecord(query)
            else -> byteArrayOf()
        }
    }

    @RequiresApi(29)
    private fun dnsRecord(query: ByteArray): ByteArray {
        val signal = CancellationSignal()
        val result = CompletableFuture<ByteArray>()
        try {
            DnsResolver.getInstance().rawQuery(null,query,DnsResolver.FLAG_EMPTY,
                { task -> task.run() },signal,object : DnsResolver.Callback<ByteArray> {
                    override fun onAnswer(answer: ByteArray, rcode: Int) { result.complete(answer) }
                    override fun onError(error: DnsResolver.DnsException) { result.complete(byteArrayOf()) }
                })
            return result.get(4,TimeUnit.SECONDS)
        } finally { signal.cancel() }
    }
}

// DNS queries may arrive before the overlay listener is ready. Serve them
// independently so startup and unrelated lookups never wait for one another.
internal fun meshChildPort(input: DataInputStream, output: DataOutputStream,
                           resolve: (Int,ByteArray) -> ByteArray = MeshMobile::resolve): Int {
    val ready = CompletableFuture<Int>()
    thread(isDaemon = true,name = "EasyTier-host") {
        val pool = ThreadPoolExecutor(6,6,20,TimeUnit.SECONDS,LinkedBlockingQueue<Runnable>()) { action ->
            Thread(action,"EasyTier-DNS").apply { isDaemon = true }
        }
        pool.allowCoreThreadTimeOut(true)
        try {
            while (true) {
                val port = input.readUnsignedShort()
                if (port != 0) {
                    if (!ready.complete(port)) break
                    continue
                }
                val kind = input.readUnsignedByte()
                val id = input.readInt()
                val size = input.readUnsignedShort()
                if (size !in 1..4096 || kind !in 1..2) break
                val query = ByteArray(size).also { input.readFully(it) }
                pool.execute {
                    val response = runCatching { resolve(kind,query) }.getOrNull()
                        ?.takeIf { it.size <= 65535 } ?: byteArrayOf()
                    runCatching {
                        synchronized(output) {
                            output.writeInt(id)
                            output.writeShort(response.size)
                            output.write(response)
                            output.flush()
                        }
                    }
                }
            }
        } catch (_: IOException) {
            // Normal on shutdown.
        } finally {
            pool.shutdownNow()
            ready.completeExceptionally(EOFException())
        }
    }
    return ready.get(30,TimeUnit.SECONDS)
}
