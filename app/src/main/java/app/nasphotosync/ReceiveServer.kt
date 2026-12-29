package app.nasphotosync

import android.content.Context
import android.os.PowerManager
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URLDecoder

/**
 * HTTP-сервер телевизора: принимает файлы с телефона.
 * /info — кто я (без пароля), /check — проверка кода, PUT /upload — сам файл.
 */
class ReceiveServer(
    private val ctx: Context,
    port: Int,
    private val deviceName: String,
    onAbuse: (String) -> Unit,
) : NanoHTTPD(port) {

    private val guard = AuthGuard(ctx, { Prefs.receiveCode(ctx) }, { Prefs.oldReceiveCodes(ctx) }, onAbuse)

    override fun serve(session: IHTTPSession): Response = try {
        if (session.uri == "/info") {
            // parts=true: умеет принимать большой файл кусками в несколько потоков
            json(JSONObject().put("app", RX_APP).put("id", Prefs.receiverId(ctx)).put("name", deviceName).put("parts", true))
        } else {
            when (guard.check(session.remoteIpAddress ?: "?", session.headers["x-token"])) {
                AuthGuard.Result.LOCKED -> text(Response.Status.FORBIDDEN, "locked")
                AuthGuard.Result.BAD -> {
                    Thread.sleep(1000) // перебор кода ещё медленнее
                    text(Response.Status.UNAUTHORIZED, "bad code")
                }
                AuthGuard.Result.OK -> when (session.uri) {
                    "/check" -> json(JSONObject().put("ok", true))
                    "/upload" -> upload(session)
                    "/begin" -> begin(session)
                    "/part" -> part(session)
                    "/end" -> end(session)
                    "/abort" -> abort(session)
                    else -> text(Response.Status.NOT_FOUND, "not found")
                }
            }
        }
    } catch (e: Exception) {
        text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
    }

    private fun upload(session: IHTTPSession): Response {
        val size = session.headers["content-length"]?.toLongOrNull()
            ?: return text(Response.Status.BAD_REQUEST, "no length")
        val raw = session.headers["x-name"] ?: return text(Response.Status.BAD_REQUEST, "no name")
        val name = safeName(URLDecoder.decode(raw, "UTF-8"))
        // Место на ТВ проверяем до приёма, чтобы не гонять файл зря (запас 200 МБ)
        val free = runCatching { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        if (size > free - 200L * 1024 * 1024) return newFixedLengthResponse(NoSpace, MIME_PLAINTEXT, "no space")
        val device = session.headers["x-device"]?.let { URLDecoder.decode(it, "UTF-8") } ?: (session.remoteIpAddress ?: "?")
        val wake = ctx.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncFile:receive")
        wake.acquire(6 * 60 * 60 * 1000L)
        ReceiveState.start(name, device, size)
        val body = Limited(session.inputStream, size)
        return try {
            val saved = TvSaver.save(ctx, name, body)
            if (body.left > 0) throw IOException("connection closed")
            ReceiveState.finish(true, saved)
            AppLog.add(ctx, str(R.string.log_rx_saved, saved, formatBytes(size), device))
            json(JSONObject().put("ok", true))
        } catch (e: Exception) {
            ReceiveState.finish(false)
            AppLog.add(ctx, str(R.string.log_rx_failed, name, e.message ?: e.javaClass.simpleName))
            text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        } finally {
            runCatching { wake.release() }
        }
    }

    // ===================== Приём кусками =====================

    private class Job(
        val id: String, val name: String, val device: String, val size: Long,
        val file: TvSaver.Partial, val wake: PowerManager.WakeLock,
    ) {
        val received = java.util.concurrent.atomic.AtomicLong()
        @Volatile var touched = android.os.SystemClock.elapsedRealtime()
    }

    private val jobs = java.util.concurrent.ConcurrentHashMap<String, Job>()

    /** Брошенные приёмы (отправитель пропал) убираем через 2 минуты тишины. */
    private fun cleanup() {
        val now = android.os.SystemClock.elapsedRealtime()
        for (j in jobs.values) if (now - j.touched > 120_000) drop(j, "timeout")
    }

    private fun drop(j: Job, reason: String) {
        if (jobs.remove(j.id) == null) return
        j.file.abort()
        runCatching { j.wake.release() }
        ReceiveState.finish(false)
        AppLog.add(ctx, str(R.string.log_rx_failed, j.name, reason))
    }

    private fun begin(session: IHTTPSession): Response {
        cleanup()
        val size = session.headers["x-size"]?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no size")
        val raw = session.headers["x-name"] ?: return text(Response.Status.BAD_REQUEST, "no name")
        val name = safeName(URLDecoder.decode(raw, "UTF-8"))
        val free = runCatching { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        if (size > free - 200L * 1024 * 1024) return newFixedLengthResponse(NoSpace, MIME_PLAINTEXT, "no space")
        val device = session.headers["x-device"]?.let { URLDecoder.decode(it, "UTF-8") } ?: (session.remoteIpAddress ?: "?")
        val file = TvSaver.begin(ctx, name, size)
        val wake = ctx.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SyncFile:receive")
        wake.acquire(6 * 60 * 60 * 1000L)
        val id = java.util.UUID.randomUUID().toString()
        jobs[id] = Job(id, name, device, size, file, wake)
        ReceiveState.start(name, device, size)
        return json(JSONObject().put("id", id))
    }

    private fun part(session: IHTTPSession): Response {
        val j = jobs[session.parameters["id"]?.firstOrNull()] ?: return text(Response.Status.NOT_FOUND, "no job")
        val offset = session.parameters["offset"]?.firstOrNull()?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no offset")
        val len = session.headers["content-length"]?.toLongOrNull() ?: return text(Response.Status.BAD_REQUEST, "no length")
        if (offset < 0 || offset + len > j.size) return text(Response.Status.BAD_REQUEST, "bad range")
        return try {
            j.file.write(offset, len, session.inputStream) { n ->
                j.received.addAndGet(n.toLong()); j.touched = android.os.SystemClock.elapsedRealtime(); ReceiveState.bytes(n)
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
            val saved = j.file.finish()
            ReceiveState.finish(true, saved)
            AppLog.add(ctx, str(R.string.log_rx_saved, saved, formatBytes(j.size), j.device))
            json(JSONObject().put("ok", true).put("name", saved))
        } catch (e: Exception) {
            j.file.abort()
            ReceiveState.finish(false)
            AppLog.add(ctx, str(R.string.log_rx_failed, j.name, e.message ?: e.javaClass.simpleName))
            text(Response.Status.INTERNAL_ERROR, e.message ?: "error")
        } finally {
            runCatching { j.wake.release() }
        }
    }

    private fun abort(session: IHTTPSession): Response {
        jobs[session.parameters["id"]?.firstOrNull()]?.let { drop(it, "cancelled") }
        return json(JSONObject().put("ok", true))
    }

    /** Ровно [size] байт тела запроса, со счётчиком для экрана. */
    private class Limited(input: InputStream, size: Long) : FilterInputStream(input) {
        var left = size
        override fun read(): Int {
            if (left <= 0) return -1
            return super.read().also { if (it >= 0) { left--; ReceiveState.bytes(1) } }
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) { left -= n; ReceiveState.bytes(n) }
            return n
        }
        override fun close() {} // соединение закрывает сам сервер
    }

    /** Имя без путей и запрещённых символов. */
    private fun safeName(n: String): String {
        val base = n.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[\\u0000-\\u001f<>:\"|?*]"), "_").trim().trimStart('.')
        return base.ifEmpty { "file" }.take(200)
    }

    private fun json(o: JSONObject) = newFixedLengthResponse(Response.Status.OK, "application/json", o.toString())
    private fun text(s: Response.Status, t: String) = newFixedLengthResponse(s, MIME_PLAINTEXT, t)

    companion object {
        const val RX_APP = "syncfile-rx"

        /** 507 Insufficient Storage — в NanoHTTPD такого статуса нет. */
        private val NoSpace = object : Response.IStatus {
            override fun getDescription() = "507 Insufficient Storage"
            override fun getRequestStatus() = 507
        }
    }
}
