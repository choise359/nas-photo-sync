package app.nasphotosync

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.lifecycle.LifecycleCoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Обновление из GitHub: последняя сборка лежит в релизе "latest" репозитория,
 * в описании релиза — строка versionCode=N.
 */
object Updater {
    private const val REPO = "choise359/nas-photo-sync"
    private const val API = "https://api.github.com/repos/$REPO/releases/tags/latest"
    private const val CHECK_EVERY_MS = 6 * 60 * 60 * 1000L

    data class Update(val versionCode: Long, val versionName: String, val url: String, val size: Long)

    fun currentVersionCode(ctx: Context): Long =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode

    fun currentVersionName(ctx: Context): String =
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: ""

    /** Есть ли версия новее установленной. null — нет или не удалось узнать. */
    fun check(ctx: Context): Update? {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 15_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "SyncFile-Android")
        try {
            if (c.responseCode != 200) throw IOException("GitHub ответил ${c.responseCode}")
            val o = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val body = o.optString("body")
            val code = Regex("versionCode=(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: return null
            val name = Regex("versionName=([\\w.]+)").find(body)?.groupValues?.get(1) ?: code.toString()
            val assets = o.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) {
                    ctx.getSharedPreferences("updater", Context.MODE_PRIVATE).edit()
                        .putLong("lastCheck", System.currentTimeMillis()).apply()
                    return if (code > currentVersionCode(ctx))
                        Update(code, name, a.getString("browser_download_url"), a.optLong("size")) else null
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

    /** Скачивает APK в кэш приложения. */
    fun download(ctx: Context, u: Update, onProgress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "update").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "SyncFile-${u.versionName}.apk")
        var url = URL(u.url)
        var c: HttpURLConnection
        var hops = 0
        while (true) {
            c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", "SyncFile-Android")
            val code = c.responseCode
            if (code in 300..399 && hops < 5) {
                url = URL(url, c.getHeaderField("Location"))
                c.disconnect()
                hops++
                continue
            }
            if (code != 200) {
                c.disconnect()
                throw IOException("скачивание не удалось ($code)")
            }
            break
        }
        try {
            val total = c.contentLengthLong.takeIf { it > 0 } ?: u.size
            c.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(128 * 1024)
                    var done = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        return file
    }

    fun canInstall(ctx: Context): Boolean = ctx.packageManager.canRequestPackageInstalls()

    /** Один раз Android просит разрешить SyncFile ставить приложения. */
    fun openInstallPermission(activity: Activity) {
        activity.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${activity.packageName}"))
        )
    }

    fun install(ctx: Context, apk: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", apk)
        ctx.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Диалог: скачать и установить. */
    fun runUpdate(activity: Activity, scope: LifecycleCoroutineScope, u: Update) {
        if (!canInstall(activity)) {
            AlertDialog.Builder(activity)
                .setTitle("Нужно одно разрешение")
                .setMessage("Чтобы ставить обновления, разреши SyncFile устанавливать приложения. " +
                    "Включи переключатель, вернись назад и нажми «Обновить» ещё раз.")
                .setPositiveButton("Открыть настройки") { _, _ -> openInstallPermission(activity) }
                .setNegativeButton("Отмена", null)
                .show()
            return
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Обновление до ${u.versionName}")
            .setMessage("Скачиваю… 0%")
            .setCancelable(false)
            .show()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    download(activity, u) { pct ->
                        activity.runOnUiThread { dialog.setMessage("Скачиваю… $pct%") }
                    }
                }
            }
            dialog.dismiss()
            result.onSuccess { install(activity, it) }
                .onFailure {
                    AlertDialog.Builder(activity)
                        .setTitle("Не получилось скачать")
                        .setMessage(it.message ?: it.javaClass.simpleName)
                        .setPositiveButton("ОК", null)
                        .show()
                }
        }
    }
}
