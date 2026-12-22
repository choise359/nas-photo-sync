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
class PhotoServer(private val ctx: Context, port: Int) : NanoHTTPD(port) {

    override fun serve(session: IHTTPSession): Response = try {
        if (session.headers["x-token"] != Prefs.sourcePassword(ctx)) {
            newFixedLengthResponse(Response.Status.UNAUTHORIZED, MIME_PLAINTEXT, "bad password")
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
