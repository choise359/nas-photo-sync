package app.syncfile.desktop

import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.UUID

/** Настройки в %APPDATA%\SyncFile\settings.json. */
object Settings {
    data class Known(val id: String, val name: String, val code: String, val address: String)

    val dir: File = File(System.getenv("APPDATA") ?: (System.getProperty("user.home") + "/.config"), "SyncFile").apply { mkdirs() }
    private val file = File(dir, "settings.json")
    private var o: JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @Synchronized private fun save() = runCatching { file.writeText(o.toString(2)) }

    val id: String @Synchronized get() = o.optString("id").ifEmpty { UUID.randomUUID().toString().also { o.put("id", it); save() } }

    val code: String @Synchronized get() = o.optString("code").ifEmpty { newCode() }

    @Synchronized fun newCode(): String {
        val c = (100000 + SecureRandom().nextInt(900000)).toString()
        o.put("code", c); save()
        return c
    }

    /** Язык интерфейса: "" — как в системе, "ru", "en". */
    var language: String
        @Synchronized get() = o.optString("lang")
        @Synchronized set(v) { o.put("lang", v); save() }

    /** Папка для принятых файлов: Загрузки\SyncFile. */
    val saveDir: File @Synchronized get() {
        val custom = o.optString("saveDir")
        val d = if (custom.isNotEmpty()) File(custom) else File(System.getProperty("user.home"), "Downloads/SyncFile")
        d.mkdirs()
        return d
    }

    @Synchronized fun known(): Map<String, Known> {
        val k = o.optJSONObject("known") ?: return emptyMap()
        return k.keySet().associateWith { id ->
            val r = k.getJSONObject(id)
            Known(id, r.optString("name"), r.optString("code"), r.optString("address"))
        }
    }

    @Synchronized fun saveKnown(r: Known) {
        val k = o.optJSONObject("known") ?: JSONObject().also { o.put("known", it) }
        k.put(r.id, JSONObject().put("name", r.name).put("code", r.code).put("address", r.address))
        save()
    }
}
