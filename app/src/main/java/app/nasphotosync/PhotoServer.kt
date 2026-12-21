package app.nasphotosync

import android.content.Context
import android.os.Build
import fi.iki.elonen.NanoHTTPD
import org.json.JSONObject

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
            "/list" -> json(MediaLibrary.listJson(ctx, Prefs.sourceFolders(ctx)))
            "/file" -> serveFile(session)
            else -> newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        }
    } catch (e: Exception) {
        AppLog.add(ctx, "Ошибка раздачи: ${e.message ?: e.javaClass.simpleName}")
        newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, e.message ?: "error")
    }

    private fun serveFile(session: IHTTPSession): Response {
        val kind = session.parameters["kind"]?.firstOrNull() ?: ""
        val id = session.parameters["id"]?.firstOrNull()?.toLongOrNull()
            ?: return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "no id")
        val f = MediaLibrary.open(ctx, kind, id, Prefs.sourceFolders(ctx))
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "not found")
        return newFixedLengthResponse(Response.Status.OK, f.mime, f.stream, f.size)
    }

    private fun json(text: String) =
        newFixedLengthResponse(Response.Status.OK, "application/json", text)
}
