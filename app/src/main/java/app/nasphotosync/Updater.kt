package app.nasphotosync

import android.content.Context
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Только для сборки из GitHub: узнаёт, есть ли новая версия в релизе "latest".
 * Сам ничего не ставит — открывает скачивание в браузере, установку подтверждает пользователь.
 * (Магазины запрещают приложениям обновляться в обход них, поэтому в сборках для магазинов этого нет.)
 */
object Updater {
    const val REPO = "choise359/nas-photo-sync"
    private const val API = "https://api.github.com/repos/$REPO/releases/tags/latest"
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

    data class Update(val versionCode: Long, val versionName: String, val url: String)

    fun currentVersionCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun currentVersionName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** Есть ли версия новее установленной. null — нет. */
    fun check(ctx: Context): Update? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "SyncFile-Android")
        try {
            if (c.responseCode != 200) throw IOException("GitHub: ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            ctx.getSharedPreferences("updater", Context.MODE_PRIVATE).edit()
                .putLong("lastCheck", System.currentTimeMillis()).apply()
            val body = o.optString("body")
            val code = Regex("versionCode=(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
            val name = Regex("versionName=([\\w.]+)").find(body)?.groupValues?.get(1) ?: code.toString()
            val assets = o.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                // Только файл своей сборки: телефон не должен качать версию для ТВ и наоборот
                if (a.getString("name") == BuildConfig.APK_NAME && code > currentVersionCode(ctx)) {
                    return Update(code, name, a.getString("browser_download_url"))
                }
            }
            return null
        } finally {
            c.disconnect()
        }
    }

    /** Пора ли проверять автоматически (не чаще раза в 6 часов). */
    fun dueForCheck(ctx: Context): Boolean {
        val last = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE).getLong("lastCheck", 0)
        return System.currentTimeMillis() - last > CHECK_EVERY_MS
    }

    /** Открывает скачивание новой версии в браузере. */
    fun openDownload(ctx: Context, u: Update) = openUrl(ctx, u.url)
}
