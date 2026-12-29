package app.nasphotosync

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Телефон → телевизор: узнать, кто это, проверить код, отправить файл. */
object ReceiverClient {
    /** [parts] — получатель умеет принимать большой файл кусками в несколько потоков. */
    data class Info(val id: String, val name: String, val address: String, val parts: Boolean = false)

    class BadCodeException : IOException("bad code")
    class LockedException : IOException("locked")
    class NoSpaceException : IOException(str(R.string.send_no_space_tv))

    private const val RX_APP = "syncfile-rx"

    private fun open(address: String, path: String, code: String?, timeout: Int = 3000): HttpURLConnection {
        val c = URL("http://$address$path").openConnection() as HttpURLConnection
        c.connectTimeout = timeout
        c.readTimeout = 60_000
        code?.let { c.setRequestProperty("X-Token", it) }
        c.setRequestProperty("X-Device", URLEncoder.encode(android.os.Build.MODEL, "UTF-8"))
        return c
    }

    private fun checkCode(c: HttpURLConnection) {
        when (c.responseCode) {
            401 -> throw BadCodeException()
            403 -> throw LockedException()
            507 -> throw NoSpaceException()
            in 200..299 -> {}
            else -> throw IOException("HTTP ${c.responseCode}")
        }
    }

    /** Кто отвечает по адресу; null — это не телевизор с SyncFile. */
    fun info(address: String): Info? = runCatching {
        val c = open(address, "/info", null, 1500)
        try {
            if (c.responseCode != 200) return null
            val o = JSONObject(c.inputStream.bufferedReader().readText())
            if (o.optString("app") != RX_APP) return null
            Info(o.getString("id"), o.optString("name", address), address, o.optBoolean("parts", false))
        } finally {
            c.disconnect()
        }
    }.getOrNull()

    fun check(address: String, code: String) {
        val c = open(address, "/check", code)
        try { checkCode(c) } finally { c.disconnect() }
    }

    fun upload(address: String, code: String, name: String, size: Long, input: InputStream) {
        val c = open(address, "/upload", code, 5000)
        c.requestMethod = "PUT"
        c.doOutput = true
        c.setFixedLengthStreamingMode(size)
        c.setRequestProperty("X-Name", URLEncoder.encode(name, "UTF-8"))
        c.setRequestProperty("Content-Type", "application/octet-stream")
        try {
            c.outputStream.use { out -> input.copyTo(out, 256 * 1024) }
            checkCode(c)
        } finally {
            c.disconnect()
        }
    }

    // ===================== Большие файлы: кусками в несколько потоков =====================

    /** Файлы от этого размера идут кусками, если получатель умеет. */
    const val PARTS_FROM = 16L * 1024 * 1024
    private const val PART = 8L * 1024 * 1024
    private const val THREADS = 4

    /**
     * Отправляет файл кусками по 8 МБ, по 4 куска одновременно: один поток не загружает Wi‑Fi полностью.
     * [channel] читается с нужных мест из нескольких потоков (позиционное чтение потокобезопасно).
     */
    fun uploadParts(
        address: String, code: String, name: String, size: Long,
        channel: java.nio.channels.FileChannel, onBytes: (Int) -> Unit, isCancelled: () -> Boolean,
    ) {
        val id = run {
            val c = open(address, "/begin", code, 5000)
            c.requestMethod = "POST"
            c.setRequestProperty("X-Name", URLEncoder.encode(name, "UTF-8"))
            c.setRequestProperty("X-Size", size.toString())
            try {
                checkCode(c)
                JSONObject(c.inputStream.bufferedReader().readText()).getString("id")
            } finally { c.disconnect() }
        }
        val offsets = (0 until size step PART).toList()
        val next = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(THREADS)
        try {
            repeat(THREADS) {
                pool.execute {
                    while (failed.get() == null && !isCancelled()) {
                        val i = next.getAndIncrement()
                        if (i >= offsets.size) break
                        val off = offsets[i]
                        val len = minOf(PART, size - off)
                        var tries = 0
                        while (true) {
                            var sent = 0L
                            try {
                                sendPart(address, code, id, off, len, channel, isCancelled) { n -> sent += n; onBytes(n) }
                                break
                            } catch (e: Throwable) {
                                // Сорвался кусок — пробуем ещё раз, но без двойного счёта байт
                                onBytes(-sent.toInt())
                                if (++tries >= 2 || e is BadCodeException || isCancelled()) { failed.compareAndSet(null, e); break }
                            }
                        }
                    }
                }
            }
            pool.shutdown()
            pool.awaitTermination(7, java.util.concurrent.TimeUnit.DAYS)
        } finally {
            pool.shutdownNow()
        }
        val err = failed.get() ?: if (isCancelled()) IOException("cancelled") else null
        if (err != null) {
            runCatching { val c = open(address, "/abort?id=$id", code); c.requestMethod = "POST"; c.responseCode; c.disconnect() }
            throw err
        }
        val c = open(address, "/end?id=$id", code, 5000)
        c.requestMethod = "POST"
        try { checkCode(c) } finally { c.disconnect() }
    }

    private fun sendPart(
        address: String, code: String, id: String, off: Long, len: Long,
        channel: java.nio.channels.FileChannel, isCancelled: () -> Boolean, onBytes: (Int) -> Unit,
    ) {
        val c = open(address, "/part?id=$id&offset=$off", code, 5000)
        c.requestMethod = "PUT"
        c.doOutput = true
        c.setFixedLengthStreamingMode(len)
        c.setRequestProperty("Content-Type", "application/octet-stream")
        try {
            c.outputStream.use { out ->
                val buf = java.nio.ByteBuffer.allocate(256 * 1024)
                var pos = off
                val end = off + len
                while (pos < end) {
                    if (isCancelled()) throw IOException("cancelled")
                    buf.clear()
                    buf.limit(minOf(buf.capacity().toLong(), end - pos).toInt())
                    val n = channel.read(buf, pos)
                    if (n <= 0) throw IOException("read failed")
                    out.write(buf.array(), 0, n)
                    pos += n
                    onBytes(n)
                }
            }
            checkCode(c)
        } finally { c.disconnect() }
    }
}
