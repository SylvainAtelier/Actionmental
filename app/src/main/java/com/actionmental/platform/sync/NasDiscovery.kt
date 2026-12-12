package com.actionmental.platform.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors

/** 局域网里一台开着 SMB 的机器。[name] 来自 mDNS 或 NetBIOS，都没有时为 null。 */
data class NasHost(val address: String, val name: String?)

/**
 * 找局域网里的 NAS，两路并行、各自边找边报：
 * - mDNS（`_smb._tcp`）：QNAP、Synology、macOS 都会广播，带着设备名；
 * - 扫描本机所在网段的 445 端口，再用 NetBIOS 问名字：兜住关掉了 mDNS 的设备。
 * 只扫 Wi-Fi / 以太网的网段，不碰 VPN 与移动网络。同一地址可能报两次，由调用方按地址合并。
 */
class NasDiscovery(private val context: Context) {

    /** 扫完网段、再给 mDNS 留一点时间后自行结束。 */
    fun discover(): Flow<NasHost> = channelFlow {
        launch {
            scan { send(it) }
            delay(MDNS_GRACE_MS)
            close()
        }
        val nsd = context.getSystemService(NsdManager::class.java)
        val listener = nsd?.let { manager -> mdns(manager) { trySend(it) } }
        awaitClose { listener?.let { runCatching { nsd.stopServiceDiscovery(it) } } }
    }.flowOn(Dispatchers.IO)

    // --- 网段扫描 -------------------------------------------------------------

    private suspend fun scan(emit: suspend (NasHost) -> Unit) {
        val gate = Semaphore(SCAN_PARALLELISM)
        kotlinx.coroutines.coroutineScope {
            for (address in candidates()) {
                launch {
                    gate.withPermit {
                        if (open(address)) emit(NasHost(address, netbiosName(address)))
                    }
                }
            }
        }
    }

    /** 本机在局域网里的 IPv4 所在网段；大于 /24 的网段只扫自己所在的那个 /24。 */
    private fun candidates(): List<String> {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        @Suppress("DEPRECATION")
        val networks = cm.allNetworks.filter { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@filter false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
        }
        val out = LinkedHashSet<String>()
        for (network in networks) {
            for (link in cm.getLinkProperties(network)?.linkAddresses.orEmpty()) {
                val own = link.address as? Inet4Address ?: continue
                if (own.isLoopbackAddress || own.isLinkLocalAddress) continue
                val prefix = link.prefixLength.coerceAtLeast(24)
                if (prefix >= 31) continue
                val ip = own.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                val mask = -1 shl (32 - prefix)
                val base = ip and mask
                for (host in 1 until (1 shl (32 - prefix)) - 1) {
                    val candidate = base or host
                    if (candidate != ip) out.add(dotted(candidate))
                }
            }
        }
        return out.toList()
    }

    private fun open(address: String): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(address, SMB_PORT), PORT_TIMEOUT_MS) }
        true
    }.getOrDefault(false)

    private fun netbiosName(address: String): String? = runCatching {
        DatagramSocket().use { socket ->
            socket.soTimeout = NETBIOS_TIMEOUT_MS
            val query = NetBios.nodeStatusQuery(address.hashCode())
            socket.send(DatagramPacket(query, query.size, InetAddress.getByName(address), NetBios.PORT))
            val buf = ByteArray(1024)
            val reply = DatagramPacket(buf, buf.size)
            socket.receive(reply)
            NetBios.parseName(buf.copyOf(reply.length))
        }
    }.getOrNull()

    // --- mDNS ----------------------------------------------------------------

    private fun mdns(manager: NsdManager, emit: (NasHost) -> Unit): NsdManager.DiscoveryListener? {
        val resolver = Executors.newSingleThreadExecutor()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                // 低版本一次只能解析一个服务，串行排队
                resolver.execute { resolve(manager, info)?.let(emit) }
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = resolver.shutdownNow().let { }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = resolver.shutdownNow().let { }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        return runCatching {
            manager.discoverServices(SMB_SERVICE, NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        }.getOrNull()
    }

    /** 阻塞到解析完成或超时，在 [mdns] 的单线程里调用。 */
    private fun resolve(manager: NsdManager, info: NsdServiceInfo): NasHost? {
        val done = java.util.concurrent.CompletableFuture<NasHost?>()
        val name = info.serviceName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val callback = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) { done.complete(null) }
                override fun onServiceUpdated(resolved: NsdServiceInfo) {
                    val v4 = resolved.hostAddresses.firstOrNull { it is Inet4Address }
                    if (v4 != null) done.complete(NasHost(v4.hostAddress!!, name))
                }
                override fun onServiceLost() = Unit
                override fun onServiceInfoCallbackUnregistered() = Unit
            }
            manager.registerServiceInfoCallback(info, Runnable::run, callback)
            val host = runCatching { done.get(RESOLVE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
            runCatching { manager.unregisterServiceInfoCallback(callback) }
            return host
        }
        @Suppress("DEPRECATION")
        manager.resolveService(info, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { done.complete(null) }
            override fun onServiceResolved(resolved: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                done.complete((resolved.host as? Inet4Address)?.hostAddress?.let { NasHost(it, name) })
            }
        })
        return runCatching { done.get(RESOLVE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
    }

    private companion object {
        const val SMB_SERVICE = "_smb._tcp."
        const val SMB_PORT = 445
        const val SCAN_PARALLELISM = 64
        const val PORT_TIMEOUT_MS = 400
        const val NETBIOS_TIMEOUT_MS = 700
        const val RESOLVE_TIMEOUT_MS = 3_000L
        const val MDNS_GRACE_MS = 1_500L

        fun dotted(ip: Int) = "${ip ushr 24 and 0xFF}.${ip ushr 16 and 0xFF}.${ip ushr 8 and 0xFF}.${ip and 0xFF}"
    }
}
