package app.nasphotosync

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Телефон → телевизор: узнать, кто это, проверить код, отправить файл. */
object ReceiverClient {
    data class Info(val id: String, val name: String, val address: String)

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
            Info(o.getString("id"), o.optString("name", address), address)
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
}
