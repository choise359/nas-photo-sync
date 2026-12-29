package app.syncfile.desktop

import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import kotlin.concurrent.thread

/** Тот же протокол, что у Android-приложения: порт 8766, /info, /check, PUT /upload. */
object Proto {
    const val PORT = 8766
    const val TYPE = "_syncfilerx._tcp.local."
    const val APP = "syncfile-rx"

    val deviceName: String = runCatching { System.getenv("COMPUTERNAME") ?: InetAddress.getLocalHost().hostName }
        .getOrNull()?.takeIf { it.isNotBlank() } ?: "PC"
}

/** Адреса компьютера в домашней сети (без VPN и виртуальных адаптеров), Wi‑Fi/Ethernet первыми. */
fun localAddresses(): List<Pair<Inet4Address, Int>> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .filter { i ->
            val n = (i.displayName + " " + i.name).lowercase()
            listOf("virtualbox", "vmware", "hyper-v", "vethernet", "tap", "tun", "wireguard", "openvpn", "vpn", "loopback", "bluetooth")
                .none { n.contains(it) }
        }
        .flatMap { i -> i.interfaceAddresses.mapNotNull { a -> (a.address as? Inet4Address)?.takeIf { it.isSiteLocalAddress }?.let { it to a.networkPrefixLength.toInt() } } }
}.getOrDefault(emptyList())

// ===================== Приём =====================

data class Transfer(val name: String, val device: String, val bytes: Long, val total: Long, val speed: Long)
data class Received(val file: File, val size: Long, val device: String, val time: Long) { val name: String get() = file.name }

object ReceiveState {
    val listening = MutableStateFlow<String?>(null)
    val transfer = MutableStateFlow<Transfer?>(null)
    val recent = MutableStateFlow<List<Received>>(emptyList())
    /** Порт занят: приём включить не удалось. */
    val portBusy = MutableStateFlow(false)
    /** Адрес, с которого трижды ввели неверный код (приём выключен защитой); null — всё в порядке. */
    val alert = MutableStateFlow<String?>(null)
    /** Срабатывания защиты — для уведомления Windows. */
    val alertEvents = Channel<String>(Channel.CONFLATED)
}

/**
 * Защита кода от перебора: после [MAX_FAILS] неверных кодов (со всех устройств вместе)
 * никого не пускает и вызывает [onAbuse]. Верный код обнуляет счёт только своего устройства.
 */
class Guard(
    private val password: () -> String,
    private val oldPasswords: () -> Collection<String>,
    private val onAbuse: (String) -> Unit,
) {
    enum class Result { OK, BAD, LOCKED }
    companion object { const val MAX_FAILS = 3 }

    private val fails = HashMap<String, Int>()
    private var tripped = false

    @Synchronized fun check(ip: String, token: String?): Result {
        if (tripped) return Result.LOCKED
        val t = Codes.normalize(token ?: "")
        if (t.isEmpty()) return Result.BAD // запрос вовсе без кода — это не подбор
        if (t == Codes.normalize(password())) { fails.remove(ip); return Result.OK }
        if (t in oldPasswords()) return Result.BAD
        fails[ip] = (fails[ip] ?: 0) + 1
        if (fails.values.sum() < MAX_FAILS) return Result.BAD
        tripped = true
        onAbuse(ip)
        return Result.LOCKED
    }
}

/** Включает и выключает приём на компьютере. */
object Receiver {
    private var server: ReceiveServer? = null

    /** Включить вручную (или при запуске программы, если приём не выключали). */
    @Synchronized fun start() {
        Settings.receiveEnabled = true
        Settings.alertFrom = ""
        ReceiveState.alert.value = null
        ReceiveState.portBusy.value = false
        if (server != null) return
        val s = ReceiveServer(::onAbuse)
        try {
            s.start(30_000, false)
        } catch (e: IOException) {
            ReceiveState.portBusy.value = true
            return
        }
        server = s
        val ip = localAddresses().firstOrNull()?.first?.hostAddress ?: "?"
        ReceiveState.listening.value = "$ip:${Proto.PORT}"
        Announce.start()
    }

    @Synchronized fun stop() {
        Settings.receiveEnabled = false
        shutdown()
    }

    /** Остановить без запоминания: при выходе из программы. */
    @Synchronized fun shutdown() {
        ReceiveState.listening.value = null
        ReceiveState.portBusy.value = false
        server?.let { runCatching { it.stop() } }
        server = null
        Announce.stop()
    }

    private fun onAbuse(ip: String) {
        Settings.receiveEnabled = false
        Settings.alertFrom = ip
        Settings.newCode()
        ReceiveState.alert.value = ip
        ReceiveState.alertEvents.trySend(ip)
        thread(isDaemon = true) {
            Thread.sleep(700) // даём уйти ответу «слишком много неверных кодов»
            stop()
        }
    }
}

class ReceiveServer(onAbuse: (String) -> Unit) : NanoHTTPD(Proto.PORT) {
    private val guard = Guard({ Settings.code }, { Settings.oldCodes() }, onAbuse)

    override fun serve(session: IHTTPSession): Response = try {
        if (session.uri == "/info") {
            // parts=true: умеет принимать большой файл кусками в несколько потоков
            json(JSONObject().put("app", Proto.APP).put("id", Settings.id).put("name", Proto.deviceName).put("parts", true))
        } else when (guard.check(session.remoteIpAddress ?: "?", session.headers["x-token"])) {
            Guard.Result.LOCKED -> text(Response.Status.FORBIDDEN, "locked")
            Guard.Result.BAD -> { Thread.sleep(1000); text(Response.Status.UNAUTHORIZED, "bad code") }
            Guard.Result.OK -> when (session.uri) {
                "/check" -> json(JSONObject().put("ok", true))
                "/upload" -> upload(session)
                "/begin" -> begin(session)
                "/part" -> part(session)
                "/end" -> end(session)
                "/abort" -> abort(session)
                else -> text(Response.Status.NOT_FOUND, "not found")
            }
        }
    } catch (e: Exception) {
        text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
    }

    // ===================== Приём кусками =====================

    private class Job(val id: String, val target: File, val part: File, val raf: java.io.RandomAccessFile, val device: String, val size: Long) {
        val received = java.util.concurrent.atomic.AtomicLong()
        @Volatile var touched = System.currentTimeMillis()
        var tick = System.currentTimeMillis(); var tickBytes = 0L; var speed = 0.0
    }

    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    private fun drop(j: Job) {
        if (jobs.remove(j.id) == null) return
        runCatching { j.raf.close() }
        j.part.delete()
        ReceiveState.transfer.value = null
    }

    private fun begin(session: IHTTPSession): Response {
        val now = System.currentTimeMillis()
        jobs.values.filter { now - it.touched > 120_000 }.forEach { drop(it) } // брошенные отправителем
        val size = session.headers["x-size"]?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no size")
        val name = safeName(URLDecoder.decode(session.headers["x-name"] ?: return text(Response.Status.BAD_REQUEST, "no name"), "UTF-8"))
        val device = session.headers["x-device"]?.let { URLDecoder.decode(it, "UTF-8") } ?: (session.remoteIpAddress ?: "?")
        val dir = Settings.saveDir
        if (size > dir.usableSpace - 200L * 1024 * 1024) return newFixedLengthResponse(NoSpace, MIME_PLAINTEXT, "no space")
        val target = synchronized(this) {
            uniqueFile(dir, name).also { File(dir, it.name + ".part").createNewFile() }
        }
        val part = File(dir, target.name + ".part")
        val raf = java.io.RandomAccessFile(part, "rw").apply { setLength(size) }
        val id = java.util.UUID.randomUUID().toString()
        jobs[id] = Job(id, target, part, raf, device, size)
        ReceiveState.transfer.value = Transfer(target.name, device, 0, size, 0)
        return json(JSONObject().put("id", id))
    }

    private fun part(session: IHTTPSession): Response {
        val j = jobs[session.parameters["id"]?.firstOrNull()] ?: return text(Response.Status.NOT_FOUND, "no job")
        val offset = session.parameters["offset"]?.firstOrNull()?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no offset")
        val len = session.headers["content-length"]?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no length")
        if (offset < 0 || offset + len > j.size) return text(Response.Status.BAD_REQUEST, "bad range")
        return try {
            val ch = j.raf.channel
            val input = session.inputStream
            val buf = ByteArray(256 * 1024)
            var pos = offset; var left = len
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("connection closed")
                val bb = java.nio.ByteBuffer.wrap(buf, 0, n)
                while (bb.hasRemaining()) pos += ch.write(bb, pos)
                left -= n
                val done = j.received.addAndGet(n.toLong())
                val now = System.currentTimeMillis()
                j.touched = now
                synchronized(j) {
                    if (now - j.tick >= 500) {
                        val inst = (done - j.tickBytes) * 1000.0 / (now - j.tick)
                        j.speed = if (j.speed == 0.0) inst else j.speed * 0.6 + inst * 0.4
                        j.tick = now; j.tickBytes = done
                        ReceiveState.transfer.value = Transfer(j.target.name, j.device, done, j.size, j.speed.toLong())
                    }
                }
            }
            json(JSONObject().put("ok", true))
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        }
    }

    private fun end(session: IHTTPSession): Response {
        val j = jobs[session.parameters["id"]?.firstOrNull()] ?: return text(Response.Status.NOT_FOUND, "no job")
        if (j.received.get() < j.size) return text(Response.Status.BAD_REQUEST, "incomplete")
        jobs.remove(j.id)
        return try {
            j.raf.close()
            if (!j.part.renameTo(j.target)) throw IOException("rename failed")
            ReceiveState.recent.value = (listOf(Received(j.target, j.size, j.device, System.currentTimeMillis())) + ReceiveState.recent.value).take(10)
            json(JSONObject().put("ok", true).put("name", j.target.name))
        } catch (e: Exception) {
            j.part.delete()
            text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        } finally {
            ReceiveState.transfer.value = null
        }
    }

    private fun abort(session: IHTTPSession): Response {
        jobs[session.parameters["id"]?.firstOrNull()]?.let { drop(it) }
        return json(JSONObject().put("ok", true))
    }

    private fun upload(session: IHTTPSession): Response {
        val size = session.headers["content-length"]?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no length")
        val name = safeName(URLDecoder.decode(session.headers["x-name"] ?: return text(Response.Status.BAD_REQUEST, "no name"), "UTF-8"))
        val device = session.headers["x-device"]?.let { URLDecoder.decode(it, "UTF-8") } ?: (session.remoteIpAddress ?: "?")
        val dir = Settings.saveDir
        if (size > dir.usableSpace - 200L * 1024 * 1024) return newFixedLengthResponse(NoSpace, MIME_PLAINTEXT, "no space")

        val target = uniqueFile(dir, name)
        val part = File(dir, target.name + ".part")
        ReceiveState.transfer.value = Transfer(target.name, device, 0, size, 0)
        val started = System.currentTimeMillis()
        var tick = started; var tickBytes = 0L; var speed = 0.0
        return try {
            var done = 0L
            part.outputStream().buffered(1 shl 20).use { out ->
                val input = session.inputStream
                val buf = ByteArray(256 * 1024)
                while (done < size) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), size - done).toInt())
                    if (n < 0) throw IOException("connection closed")
                    out.write(buf, 0, n)
                    done += n
                    val now = System.currentTimeMillis()
                    if (now - tick >= 500) {
                        val inst = (done - tickBytes) * 1000.0 / (now - tick)
                        speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                        tick = now; tickBytes = done
                        ReceiveState.transfer.value = Transfer(target.name, device, done, size, speed.toLong())
                    }
                }
            }
            if (!part.renameTo(target)) throw IOException("rename failed")
            ReceiveState.recent.value = (listOf(Received(target, size, device, System.currentTimeMillis())) + ReceiveState.recent.value).take(10)
            json(JSONObject().put("ok", true))
        } catch (e: Exception) {
            part.delete()
            text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        } finally {
            ReceiveState.transfer.value = null
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        var i = 2
        while (f.exists() || File(dir, f.name + ".part").exists()) {
            f = File(dir, name.substring(0, dot) + " ($i)" + name.substring(dot)); i++
        }
        return f
    }

    private fun safeName(n: String): String {
        val base = n.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_").trim().trimStart('.').trimEnd('.', ' ')
        return base.ifEmpty { "file" }.take(200)
    }

    private fun json(o: JSONObject) = newFixedLengthResponse(Response.Status.OK, "application/json", o.toString())
    private fun text(s: Response.Status, t: String) = newFixedLengthResponse(s, MIME_PLAINTEXT, t)

    private object NoSpace : Response.IStatus {
        override fun getDescription() = "507 Insufficient Storage"
        override fun getRequestStatus() = 507
    }
}

/** Объявляет компьютер в сети, чтобы телефон нашёл его сам (mDNS). */
object Announce {
    private val dns = ArrayList<JmDNS>()

    @Synchronized fun start() {
        for ((addr, _) in localAddresses()) {
            runCatching {
                val j = JmDNS.create(addr, Proto.deviceName)
                j.registerService(ServiceInfo.create(Proto.TYPE, Proto.deviceName, Proto.PORT, "SyncFile"))
                dns.add(j)
            }
        }
    }

    @Synchronized fun stop() {
        dns.forEach { runCatching { it.unregisterAllServices(); it.close() } }
        dns.clear()
    }
}

// ===================== Отправка =====================

data class Device(val id: String, val name: String, val address: String)

object Client {
    class BadCode : IOException("bad code")
    class Locked : IOException("locked")
    class NoSpace : IOException("no space")

    private fun open(address: String, path: String, code: String?, timeout: Int = 3000): HttpURLConnection {
        val c = URL("http://$address$path").openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = 60_000
        code?.let { c.setRequestProperty("X-Token", it) }
        c.setRequestProperty("X-Device", URLEncoder.encode(Proto.deviceName, "UTF-8"))
        return c
    }

    private fun checkCode(c: HttpURLConnection) {
        when (c.responseCode) {
            401 -> throw BadCode()
            403 -> throw Locked()
            507 -> throw NoSpace()
            in 200..299 -> {}
            else -> throw IOException("HTTP ${c.responseCode}")
        }
    }

    fun info(address: String): Device? = runCatching {
        val c = open(address, "/info", null, 1500)
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            if (o.optString("app") != Proto.APP) return null
            if (o.getString("id") == Settings.id) return null // это мы сами
            Device(o.getString("id"), o.optString("name", address), address)
        } finally { c.disconnect() }
    }.getOrNull()

    fun check(address: String, code: String) {
        val c = open(address, "/check", code)
        try { checkCode(c) } finally { c.disconnect() }
    }

    fun upload(address: String, code: String, file: File, onBytes: (Int) -> Unit, isCancelled: () -> Boolean) {
        // Большой файл и получатель умеет — кусками в 4 потока: так быстрее по Wi‑Fi
        if (file.length() >= PARTS_FROM && partsSupported(address)) {
            uploadParts(address, code, file, onBytes, isCancelled)
            return
        }
        val c = open(address, "/upload", code, 5000)
        c.requestMethod = "PUT"
        c.doOutput = true
        c.setFixedLengthStreamingMode(file.length())
        c.setRequestProperty("X-Name", URLEncoder.encode(file.name, "UTF-8"))
        c.setRequestProperty("Content-Type", "application/octet-stream")
        try {
            file.inputStream().use { input ->
                c.outputStream.use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        if (isCancelled()) throw IOException("cancelled")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        onBytes(n)
                    }
                }
            }
            checkCode(c)
        } finally { c.disconnect() }
    }
}

// ===================== Большие файлы: кусками в несколько потоков =====================

private const val PARTS_FROM = 16L * 1024 * 1024
private const val PART = 8L * 1024 * 1024
private const val THREADS = 4

/** Получатель отвечает "parts": true в /info. */
private fun partsSupported(address: String): Boolean = runCatching {
    val c = URL("http://$address/info").openConnection() as HttpURLConnection
    c.connectTimeout = 1500; c.readTimeout = 3000
    try { JSONObject(c.inputStream.bufferedReader().readText()).optBoolean("parts", false) } finally { c.disconnect() }
}.getOrDefault(false)

private fun Client.uploadParts(address: String, code: String, file: File, onBytes: (Int) -> Unit, isCancelled: () -> Boolean) {
    val size = file.length()
    fun req(path: String, method: String, timeout: Int = 5000): HttpURLConnection {
        val c = URL("http://$address$path").openConnection() as HttpURLConnection
        c.connectTimeout = timeout; c.readTimeout = 60_000; c.requestMethod = method
        c.setRequestProperty("X-Token", code)
        c.setRequestProperty("X-Device", URLEncoder.encode(Proto.deviceName, "UTF-8"))
        return c
    }
    fun check(c: HttpURLConnection) {
        when (c.responseCode) {
            401 -> throw Client.BadCode(); 403 -> throw Client.Locked(); 507 -> throw Client.NoSpace()
            in 200..299 -> {}
            else -> throw IOException("HTTP ${c.responseCode}")
        }
    }
    val id = req("/begin", "POST").let { c ->
        c.setRequestProperty("X-Name", URLEncoder.encode(file.name, "UTF-8"))
        c.setRequestProperty("X-Size", size.toString())
        try { check(c); JSONObject(c.inputStream.bufferedReader().readText()).getString("id") } finally { c.disconnect() }
    }
    val lock = Any()
    val report: (Int) -> Unit = { n -> synchronized(lock) { onBytes(n) } }
    java.io.RandomAccessFile(file, "r").use { raf ->
        val ch = raf.channel
        val offsets = (0 until size step PART).toList()
        val next = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val threads = (1..THREADS).map {
            Thread {
                while (failed.get() == null && !isCancelled()) {
                    val i = next.getAndIncrement()
                    if (i >= offsets.size) break
                    val off = offsets[i]; val len = minOf(PART, size - off)
                    var tries = 0
                    while (true) {
                        var sent = 0L
                        try {
                            val c = req("/part?id=$id&offset=$off", "PUT")
                            c.doOutput = true
                            c.setFixedLengthStreamingMode(len)
                            c.setRequestProperty("Content-Type", "application/octet-stream")
                            try {
                                c.outputStream.use { out ->
                                    val buf = java.nio.ByteBuffer.allocate(256 * 1024)
                                    var pos = off; val end = off + len
                                    while (pos < end) {
                                        if (isCancelled()) throw IOException("cancelled")
                                        buf.clear(); buf.limit(minOf(buf.capacity().toLong(), end - pos).toInt())
                                        val n = ch.read(buf, pos)
                                        if (n <= 0) throw IOException("read failed")
                                        out.write(buf.array(), 0, n)
                                        pos += n; sent += n; report(n)
                                    }
                                }
                                check(c)
                            } finally { c.disconnect() }
                            break
                        } catch (e: Throwable) {
                            report(-sent.toInt()) // кусок пошлём заново — без двойного счёта
                            if (++tries >= 2 || e is Client.BadCode || isCancelled()) { failed.compareAndSet(null, e); break }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
        }
        threads.forEach { it.join() }
        val err = failed.get() ?: if (isCancelled()) IOException("cancelled") else null
        if (err != null) {
            runCatching { req("/abort?id=$id", "POST").let { it.responseCode; it.disconnect() } }
            throw err
        }
    }
    req("/end?id=$id", "POST").let { c -> try { check(c) } finally { c.disconnect() } }
}

object Finder {
    /** Ищет телефоны и телевизоры с включённым приёмом: знакомые адреса, mDNS и перебор своей сети. */
    suspend fun find(onFound: (Device) -> Unit) = coroutineScope {
        val seen = java.util.Collections.synchronizedSet(HashSet<String>())
        fun report(d: Device?) { if (d != null && seen.add(d.id)) onFound(d) }
        val sem = Semaphore(64)
        suspend fun probe(addresses: Collection<String>) =
            addresses.map { a -> async(Dispatchers.IO) { sem.withPermit { report(Client.info(a)) } } }.awaitAll()

        probe(Settings.known().values.map { it.address }.filter { it.isNotEmpty() })

        // mDNS
        val mdns = async(Dispatchers.IO) {
            val found = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
            val list = localAddresses().mapNotNull { (a, _) -> runCatching { JmDNS.create(a) }.getOrNull() }
            val l = object : ServiceListener {
                override fun serviceAdded(e: ServiceEvent) { e.dns.requestServiceInfo(e.type, e.name, 1500) }
                override fun serviceRemoved(e: ServiceEvent) {}
                override fun serviceResolved(e: ServiceEvent) {
                    e.info.inet4Addresses.forEach { found.add("${it.hostAddress}:${e.info.port}") }
                }
            }
            list.forEach { it.addServiceListener(Proto.TYPE, l) }
            delay(3000)
            list.forEach { runCatching { it.close() } }
            found.toList()
        }
        // Перебор своей сети (до /24)
        val scan = async(Dispatchers.IO) {
            localAddresses().flatMap { (own, prefix) ->
                val p = prefix.coerceIn(24, 30)
                val ownInt = own.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
                val base = ownInt and (-1 shl (32 - p))
                (1 until (1 shl (32 - p)) - 1).map { base + it }.filter { it != ownInt }
            }.distinct().map { h ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        val ip = "${(h ushr 24) and 255}.${(h ushr 16) and 255}.${(h ushr 8) and 255}.${h and 255}"
                        val ok = runCatching { Socket().use { it.connect(InetSocketAddress(ip, Proto.PORT), 400) } }.isSuccess
                        if (ok) report(Client.info("$ip:${Proto.PORT}"))
                    }
                }
            }.awaitAll()
        }
        probe(mdns.await())
        scan.await()
    }
}

/** Для счётчика байт при чтении. */
class Counting(input: InputStream, private val on: (Int) -> Unit) : FilterInputStream(input) {
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) on(it) }
}
