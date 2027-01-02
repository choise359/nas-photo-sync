package app.nasphotosync

import org.json.JSONArray
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Получатель: забирает фото с телефона-источника, на котором включена раздача. */
class PhoneSource(private val address: String, private val password: String) : MediaSource {

    override val progress = WalkProgress()

    /** "12/340" — передаётся источнику, чтобы он показал, сколько осталось. */
    /** Подсказка для источника на поток: файлы теперь качаются параллельно. */
    val progressHint = ThreadLocal<String?>()

    private fun request(path: String, readTimeoutMs: Int = 60_000): HttpURLConnection {
        val c = URL("http://$address$path").openConnection() as HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = readTimeoutMs
        c.setRequestProperty("X-Token", password)
        c.setRequestProperty("X-Device", android.os.Build.MODEL)
        // Источник узнаёт, когда мы придём снова, и ждёт Bluetooth-сигнал только в это время
        c.setRequestProperty("X-Next-Sync", AutoSync.nextRunAt(App.ctx).toString())
        progressHint.get()?.let { c.setRequestProperty("X-Progress", it) }
        val code = try {
            c.responseCode
        } catch (e: IOException) {
            c.disconnect(); throw e
        }
        if (code == 403) {
            c.disconnect(); throw AuthException(str(R.string.err_source_locked))
        }
        if (code == 401) {
            c.disconnect(); throw AuthException(str(R.string.err_bad_source_password))
        }
        if (code != 200) {
            c.disconnect(); throw IOException(str(R.string.err_source_http, code))
        }
        return c
    }

    /** Проверяет, что телефон-источник на связи и пароль верный. */
    fun check() {
        val c = request("/ping")
        try {
            // Источник отвечает своей моделью — показываем её на главном экране: «Копирование с Pixel 8»
            runCatching {
                org.json.JSONObject(c.inputStream.bufferedReader().readText()).optString("device")
                    .takeIf { it.isNotBlank() }?.let { Prefs.setSourceName(App.ctx, it) }
            }
        } finally {
            c.disconnect()
        }
    }

    override fun walk(isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit) {
        val c = request("/list", 120_000)
        val text = try {
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
        val arr = JSONArray(text)
        for (i in 0 until arr.length()) {
            if (isCancelled()) return
            val o = arr.getJSONObject(i)
            progress.files.incrementAndGet()
            val kind = o.getString("kind")
            val id = o.getLong("id")
            onFile(
                RemoteFile(
                    key = "p8:$kind:$id",
                    locator = "kind=$kind&id=$id",
                    name = o.getString("name"),
                    size = o.getLong("size"),
                    modified = o.getLong("modified"),
                    arrived = o.getLong("added"),
                )
            )
        }
    }

    override fun <T> read(f: RemoteFile, block: (InputStream) -> T): T {
        val c = request("/file?${f.locator}")
        try {
            return java.io.BufferedInputStream(c.inputStream, 512 * 1024).use(block)
        } finally {
            c.disconnect()
        }
    }

    override fun close() {}
}
