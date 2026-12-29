package app.syncfile.desktop

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID

/** Коды: 6 знаков, латинские буквы и цифры, регистр не важен. */
object Codes {
    /** Без похожих знаков: 0 и o, 1, l и i. */
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
    const val LENGTH = 6

    fun generate(): String {
        val r = SecureRandom()
        return String(CharArray(LENGTH) { ALPHABET[r.nextInt(ALPHABET.length)] })
    }

    fun normalize(s: String): String = s.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT)

    fun pretty(s: String): String = s // без пробела: его могли принять за часть кода

    private const val RU = "йцукенгшщзфывапролдячсмить"
    private const val EN = "qwertyuiopasdfghjklzxcvbnm"

    /** Что набрали в поле кода: русская раскладка превращается в латинские буквы тех же клавиш. */
    fun typed(s: String): String = normalize(s)
        .map { c -> RU.indexOf(c).let { if (it >= 0) EN[it] else c } }
        .filter { it in 'a'..'z' || it in '0'..'9' }
        .joinToString("").take(LENGTH)
}

/** Настройки в %APPDATA%\SyncFile\settings.json. */
object Settings {
    data class Known(val id: String, val name: String, val code: String, val address: String)

    val dir: File = File(
        System.getProperty("syncfile.dir") ?: System.getenv("APPDATA") ?: (System.getProperty("user.home") + "/.config"),
        "SyncFile",
    ).apply { mkdirs() }
    private val file = File(dir, "settings.json")
    private var o: JSONObject = runCatching { JSONObject(file.readText()) }.getOrDefault(JSONObject())

    @Synchronized private fun save() { runCatching { file.writeText(o.toString(2)) } }

    val id: String @Synchronized get() = o.optString("id").ifEmpty { UUID.randomUUID().toString().also { o.put("id", it); save() } }

    /** Текущий код приёма (поток — чтобы экран обновлялся сам). */
    val codeFlow = MutableStateFlow("")

    init {
        // Цифровой код старых версий один раз меняем на новый, с буквами
        val now = o.optString("code")
        if (now.isEmpty() || (!o.optBoolean("codeV2") && Regex("\\d{6}").matches(now))) newCode() else codeFlow.value = now
    }

    val code: String get() = codeFlow.value

    @Synchronized fun newCode(): String {
        val now = Codes.normalize(o.optString("code"))
        val c = Codes.generate()
        if (now.isNotEmpty()) o.put("oldCodes", JSONArray((listOf(now) + oldCodes()).distinct().take(10)))
        o.put("code", c); o.put("codeV2", true); save()
        codeFlow.value = c
        return c
    }

    /** Прежние коды: ранее подключённые устройства пробуют их сами, это не перебор. */
    @Synchronized fun oldCodes(): List<String> = o.optJSONArray("oldCodes")?.map { it.toString() } ?: emptyList()

    /** Включён ли приём (выбор сохраняется после перезапуска). */
    var receiveEnabled: Boolean
        @Synchronized get() = o.optBoolean("receive", true)
        @Synchronized set(v) { o.put("receive", v); save() }

    /** Адрес, с которого трижды ввели неверный код; пусто — всё в порядке. */
    var alertFrom: String
        @Synchronized get() = o.optString("alertFrom")
        @Synchronized set(v) { o.put("alertFrom", v); save() }

    /** Язык: пусто — как в системе. */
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

    /** Забыть сохранённый код устройства: при следующей отправке спросим заново. */
    @Synchronized fun forget(id: String) {
        o.optJSONObject("known")?.remove(id)
        save()
    }

    @Synchronized fun saveKnown(r: Known) {
        val k = o.optJSONObject("known") ?: JSONObject().also { o.put("known", it) }
        k.put(r.id, JSONObject().put("name", r.name).put("code", r.code).put("address", r.address))
        save()
    }
}
