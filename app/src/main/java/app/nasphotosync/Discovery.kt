package app.nasphotosync

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Поиск телефона-источника в локальной сети через mDNS (NSD). */
object Discovery {
    const val TYPE = "_nasphotosync._tcp."

    /** Возвращает адрес вида "192.168.1.23:8765" или null, если не нашли за [timeoutMs]. */
    suspend fun find(ctx: Context, timeoutMs: Long = 7_000): String? = withTimeoutOrNull(timeoutMs) {
        suspendCancellableCoroutine { cont ->
            val nsd = ctx.getSystemService(NsdManager::class.java)
            val done = AtomicBoolean(false)
            lateinit var listener: NsdManager.DiscoveryListener

            fun finish(result: String?) {
                if (done.compareAndSet(false, true)) {
                    runCatching { nsd.stopServiceDiscovery(listener) }
                    if (cont.isActive) cont.resume(result)
                }
            }

            listener = object : NsdManager.DiscoveryListener {
                override fun onServiceFound(info: NsdServiceInfo) {
                    if (done.get()) return
                    @Suppress("DEPRECATION")
                    nsd.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onServiceResolved(si: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = si.host ?: return
                            val h = if (host is Inet6Address) "[${host.hostAddress}]" else host.hostAddress
                            finish("$h:${si.port}")
                        }
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                    })
                }
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = finish(null)
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onServiceLost(info: NsdServiceInfo) {}
            }

            nsd.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) runCatching { nsd.stopServiceDiscovery(listener) }
            }
        }
    }

    /** IPv4-адрес телефона в текущей сети. */
    fun localIp(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }
}
