package app.nasphotosync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Список, найденный кнопкой «Найти новые». Копирование берёт его отсюда и не обходит
 * источник второй раз (через VPN это лишние минуты, и скопируется ровно то, что показали).
 */
object ScanCache {
    private const val FILE = "scan-result.json"
    /** Старый список не используем: за это время в источнике могло многое поменяться. */
    private const val MAX_AGE_MS = 60 * 60 * 1000L

    fun save(ctx: Context, kind: String, files: List<RemoteFile>) {
        val arr = JSONArray()
        for (f in files) {
            arr.put(JSONObject().put("k", f.key).put("l", f.locator).put("n", f.name)
                .put("s", f.size).put("m", f.modified).put("a", f.arrived))
        }
        val o = JSONObject().put("kind", kind).put("time", System.currentTimeMillis()).put("files", arr)
        File(ctx.filesDir, FILE).writeText(o.toString())
    }

    /** Список для [kind] или null, если его нет или он устарел. Файл после чтения удаляется. */
    fun take(ctx: Context, kind: String): List<RemoteFile>? {
        val file = File(ctx.filesDir, FILE)
        if (!file.exists()) return null
        return try {
            val o = JSONObject(file.readText())
            if (o.getString("kind") != kind) return null
            if (System.currentTimeMillis() - o.getLong("time") > MAX_AGE_MS) return null
            val arr = o.getJSONArray("files")
            (0 until arr.length()).map {
                val f = arr.getJSONObject(it)
                RemoteFile(f.getString("k"), f.getString("l"), f.getString("n"),
                    f.getLong("s"), f.getLong("m"), f.getLong("a"))
            }
        } catch (e: Exception) {
            null
        } finally {
            file.delete()
        }
    }
}
