package app.nasphotosync

import android.content.Context
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject
import java.io.FilterInputStream
import java.io.InputStream

/**
 * HTTP-сервер телефона-источника. Отдаёт список файлов из выбранных папок и сами файлы.
 * Каждый запрос должен нести пароль раздачи в заголовке X-Token.
 */
class PhotoServer(
    private val ctx: Context,
    port: Int,
    /** Вызывается, когда неверных паролей слишком много: раздачу надо выключить. */
    private val onAbuse: () -> Unit,
) : NanoHTTPD(port) {

    companion object {
        /** Столько неверных паролей подряд с одного адреса — и он закрыт на [LOCK_MS]. */
        private const val MAX_FAILS_PER_IP = 5
        private const val LOCK_MS = 15 * 60 * 1000L
        /** Столько неверных паролей всего — раздача выключается (кто-то перебирает пароль). */
        private const val MAX_FAILS_TOTAL = 20
    }

    private val fails = HashMap<String, Int>()
    private val lockedUntil = HashMap<String, Long>()
    private var totalFails = 0

    /** null — пароль верный; иначе готовый ответ с отказом. */
    @Synchronized
    private fun checkAuth(ip: String, token: String?): Response? {
        val now = android.os.SystemClock.elapsedRealtime()
        if ((lockedUntil[ip] ?: 0) > now) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, MIME_PLAINTEXT, "locked")
        }
        if (token == Prefs.sourcePassword(ctx)) {
            fails.remove(ip)
            return null
        }
        val n = (fails[ip] ?: 0) + 1
        fails[ip] = n
        totalFails++
        AppLog.add(ctx, str(R.string.log_auth_failed, ip))
        if (n >= MAX_FAILS_PER_IP) lockedUntil[ip] = now + LOCK_MS
        if (totalFails >= MAX_FAILS_TOTAL) {
            AppLog.add(ctx, str(R.string.log_auth_abuse))
            onAbuse()
        }
        return newFixedLengthResponse(Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "bad password")
    }

    override fun serve(session: IHTTPSession): Response = try {
        val denied = checkAuth(session.remoteIpAddress ?: "?", session.headers["x-token"])
        if (denied != null) {
            // Пауза при неверном пароле делает перебор ещё медленнее
            if (denied.status == Response.Status.UNAUTHORIZED) Thread.sleep(1000)
            denied
        } else when (session.uri) {
            "/ping" -> json(JSONObject().put("app", "nasphotosync").put("device", Build.MODEL).toString())
            "/list" -> {
                SessionTracker.onList(session.remoteIpAddress, session.headers["x-device"])
                json(MediaLibrary.listJson(ctx, Prefs.sourceFolders(ctx)))
            }
            "/file" -> serveFile(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
    } catch (e: Exception) {
        AppLog.add(ctx, str(R.string.log_serve_error, e.message ?: e.javaClass.simpleName))
        newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "error")
    }

    private fun serveFile(session: IHTTPSession): Response {
        val kind = session.parameters["kind"]?.firstOrNull() ?: ""
        val id = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "no id")
        val f = MediaLibrary.open(ctx, kind, id, Prefs.sourceFolders(ctx))
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        SessionTracker.onFileStart(session.remoteIpAddress, session.headers["x-device"], f.name, session.headers["x-progress"])
        return newFixedLengthResponse(Response.Status.OK, f.mime, Tracked(java.io.BufferedInputStream(f.stream, 512 * 1024), f.size), f.size)
    }

    /** Считает отправленные байты для карточки «Активная сессия». */
    private class Tracked(input: InputStream, private val size: Long) : FilterInputStream(input) {
        private var sent = 0L
        private var closed = false
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }
        private fun count(n: Int) { sent += n; SessionTracker.onBytes(n) }
        override fun close() {
            if (!closed) { closed = true; SessionTracker.onFileDone(sent >= size) }
            super.close()
        }
    }

    private fun json(text: String) =
        newFixedLengthResponse(Response.Status.OK, "application/json", text)
}
