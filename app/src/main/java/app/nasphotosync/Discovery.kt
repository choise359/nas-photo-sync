package app.nasphotosync

import android.content.Context
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Поиск телефона-источника в локальной сети через mDNS (NSD). */
object Discovery {
    const val TYPE = "_nasphotosync._tcp."
    /** Получатели (телевизоры), к которым телефон отправляет файлы. */
    const val TYPE_RX = "_syncfilerx._tcp."
    const val PORT_RX = 8766

    /** Возвращает адрес вида "192.168.1.23:8765" или null, если не нашли за [timeoutMs]. */
    /** Свой адрес и маска в домашнем Wi‑Fi (для перебора соседей), или null. */
    fun wifiAddress(ctx: Context): Pair<Inet4Address, Int>? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue
            val la = cm.getLinkProperties(n)?.linkAddresses?.firstOrNull { it.address is Inet4Address } ?: continue
            return (la.address as Inet4Address) to la.prefixLength
        }
        return null
    }

    /** Лежит ли адрес "ip:port" в той же сети, что и наш Wi‑Fi. Неизвестно — считаем, что да. */
    fun inOurNetwork(ctx: Context, address: String): Boolean {
        val (own, prefix) = wifiAddress(ctx) ?: return true
        val host = address.substringBeforeLast(':').trim('[', ']')
        val other = runCatching { java.net.InetAddress.getByName(host) }.getOrNull() as? Inet4Address ?: return true
        val p = prefix.coerceIn(8, 32)
        val mask = if (p == 32) -1 else (-1 shl (32 - p))
        return (toInt(own) and mask) == (toInt(other) and mask)
    }

    private fun toInt(a: Inet4Address): Int = a.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }

    /**
     * Перебирает адреса своей сети (до 254 соседей) и ищет, у кого открыт порт раздачи.
     * Нужен, когда mDNS-поиск Android ничего не нашёл — а это бывает часто.
     */
    suspend fun scan(ctx: Context, port: Int = 8765): String? = kotlinx.coroutines.coroutineScope {
        val (own, prefix) = wifiAddress(ctx) ?: return@coroutineScope null
        val base = toInt(own) and (if (prefix >= 24) (-1 shl (32 - prefix.coerceAtMost(30))) else (-1 shl 8))
        val size = if (prefix >= 24) (1 shl (32 - prefix.coerceAtMost(30))) else 256
        val ownInt = toInt(own)
        val hosts = (1 until size - 1).map { base + it }.filter { it != ownInt }
        val found = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val sem = kotlinx.coroutines.sync.Semaphore(64)
        hosts.map { h ->
            launch(kotlinx.coroutines.Dispatchers.IO) {
                if (found.get() != null) return@launch
                sem.acquire()
                try {
                    if (found.get() != null) return@launch
                    val ip = "${(h ushr 24) and 255}.${(h ushr 16) and 255}.${(h ushr 8) and 255}.${h and 255}"
                    val ok = runCatching {
                        java.net.Socket().use { it.connect(java.net.InetSocketAddress(ip, port), 400) }
                    }.isSuccess
                    if (ok) found.compareAndSet(null, "$ip:$port")
                } finally {
                    sem.release()
                }
            }
        }.joinAll()
        found.get()
    }

    /** Все устройства с открытым портом [port] в своей сети. */
    suspend fun scanAll(ctx: Context, port: Int): List<String> = kotlinx.coroutines.coroutineScope {
        val (own, prefix) = wifiAddress(ctx) ?: return@coroutineScope emptyList()
        val p = prefix.coerceIn(24, 30)
        val base = toInt(own) and (-1 shl (32 - p))
        val size = 1 shl (32 - p)
        val ownInt = toInt(own)
        val sem = kotlinx.coroutines.sync.Semaphore(64)
        (1 until size - 1).map { base + it }.filter { it != ownInt }.map { h ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                sem.acquire()
                try {
                    val ip = "${(h ushr 24) and 255}.${(h ushr 16) and 255}.${(h ushr 8) and 255}.${h and 255}"
                    val ok = runCatching {
                        java.net.Socket().use { it.connect(java.net.InetSocketAddress(ip, port), 400) }
                    }.isSuccess
                    if (ok) "$ip:$port" else null
                } finally {
                    sem.release()
                }
            }
        }.awaitAll().filterNotNull()
    }

    /** Все объявившиеся через mDNS устройства типа [type] за [timeoutMs]. */
    suspend fun findAll(ctx: Context, type: String, timeoutMs: Long = 3_000): List<String> {
        val nsd = ctx.getSystemService(NsdManager::class.java)
        val found = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onServiceResolved(si: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = si.host as? java.net.Inet4Address ?: return
                        found.add("${host.hostAddress}:${si.port}")
                    }
                    override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                })
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }
        try {
            kotlinx.coroutines.delay(timeoutMs)
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
        return found.toList()
    }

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

    /**
     * Адрес телефона в локальной сети: Wi‑Fi или своя точка доступа.
     * VPN, мобильный интернет и прочие туннели пропускаем — по ним другой телефон не достучится.
     */
    fun localIp(ctx: Context): String? {
        val candidates = runCatching {
            java.net.NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback && !it.isVirtual }
                .filter { i -> listOf("tun", "ppp", "rmnet", "ccmni", "ipsec", "clat", "dummy").none { i.name.startsWith(it) } }
                .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().map { i.name to it } }
                .filter { (_, a) -> a.isSiteLocalAddress }
        }.getOrDefault(emptyList())
        // Wi‑Fi (wlan) и точка доступа (ap, swlan) — в первую очередь
        candidates.firstOrNull { (n, _) -> n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") }
            ?.let { return it.second.hostAddress }
        candidates.firstOrNull()?.let { return it.second.hostAddress }
        return activeNetworkIp(ctx)
    }

    private fun activeNetworkIp(ctx: Context): String? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val lp = cm.getLinkProperties(cm.activeNetwork) ?: return null
        return lp.linkAddresses.map { it.address }
            .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }?.hostAddress
    }
}
