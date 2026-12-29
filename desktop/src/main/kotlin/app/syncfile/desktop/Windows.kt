package app.syncfile.desktop

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.nio.channels.FileLock
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

val isWindows: Boolean = System.getProperty("os.name").startsWith("Windows")

/** Версия программы; "dev" — запуск из исходников. */
val appVersion: String = System.getProperty("syncfile.version") ?: "dev"

/** Путь к установленному SyncFile.exe (его передаёт сама программа запуска). */
val appExe: String? = System.getProperty("jpackage.app-path")?.takeIf { it.isNotBlank() }

/** Открывает Проводник с выделенным файлом; если файл уже убрали — просто папку. */
fun showInExplorer(f: File) {
    runCatching {
        // Кавычки ставим сами: в имени файла может быть запятая, а для Проводника это разделитель
        if (f.exists() && isWindows) ProcessBuilder("explorer.exe", "/select,", "\"${f.absolutePath}\"").start()
        else java.awt.Desktop.getDesktop().open(f.parentFile.takeIf { it.isDirectory } ?: Settings.saveDir)
    }
}

// ===================== Запуск вместе с Windows =====================

object Autostart {
    private const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    private const val KEY_FULL = "HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
    const val TRAY_ARG = "--tray"

    fun isOn(name: String = "SyncFile"): Boolean = isWindows && run("reg", "query", KEY, "/v", name) == 0

    /** true — получилось. Запись только для текущего пользователя, права администратора не нужны. */
    fun set(on: Boolean, exe: String, name: String = "SyncFile"): Boolean {
        if (!isWindows) return false
        if (!on) { run("reg", "delete", KEY, "/v", name, "/f"); return !isOn(name) }
        // Через .reg-файл: пути с пробелами и кириллицей записываются без искажений
        val f = File.createTempFile("syncfile", ".reg")
        return try {
            val value = "\\\"" + exe.replace("\\", "\\\\") + "\\\" " + TRAY_ARG
            val text = "\uFEFFWindows Registry Editor Version 5.00\r\n\r\n[$KEY_FULL]\r\n\"$name\"=\"$value\"\r\n"
            f.writeBytes(text.toByteArray(Charsets.UTF_16LE))
            run("reg", "import", f.absolutePath)
            isOn(name)
        } finally { f.delete() }
    }

    private fun run(vararg cmd: String): Int = runCatching {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        if (p.waitFor(10, TimeUnit.SECONDS)) p.exitValue() else { p.destroy(); -1 }
    }.getOrDefault(-1)
}

// ===================== Одна копия программы =====================

/** Второй запуск не создаёт ещё одну программу, а показывает окно уже работающей. */
object SingleInstance {
    private var lock: FileLock? = null

    /** false — программа уже запущена, её окно попросили показаться. */
    fun acquire(onShow: () -> Unit): Boolean {
        val portFile = File(Settings.dir, "instance.port")
        val got = runCatching { RandomAccessFile(File(Settings.dir, "instance.lock"), "rw").channel.tryLock() }
        if (got.isFailure) return true // не смогли проверить — лучше запуститься
        lock = got.getOrNull()
        if (lock == null) {
            runCatching { Socket(InetAddress.getLoopbackAddress(), portFile.readText().trim().toInt()).close() }
            return false
        }
        runCatching {
            val ss = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
            portFile.writeText(ss.localPort.toString())
            thread(isDaemon = true) { while (true) { runCatching { ss.accept().close() }.onSuccess { onShow() }.onFailure { return@thread } } }
        }
        return true
    }
}

// ===================== Обновление =====================

object Updater {
    private const val API = "https://api.github.com/repos/choise359/nas-photo-sync/releases/tags/latest"
    private const val ASSET = "SyncFile-Windows.exe"

    data class Update(val version: String, val url: String, val size: Long, val sha256: String?)

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "SyncFile-Windows")
    }

    /** Новая версия или null, если стоит последняя. */
    fun check(): Update? {
        val c = open(API)
        try {
            if (c.responseCode != 200) throw IOException("GitHub: ${c.responseCode}")
            return parse(c.inputStream.bufferedReader().use { it.readText() }, appVersion)
        } finally { c.disconnect() }
    }

    fun parse(json: String, current: String): Update? {
        val o = JSONObject(json)
        val v = Regex("versionName=([\\d.]+)").find(o.optString("body"))?.groupValues?.get(1)?.trimEnd('.') ?: return null
        if (!isNewer(v, current)) return null
        val assets = o.getJSONArray("assets")
        for (i in 0 until assets.length()) {
            val a = assets.getJSONObject(i)
            if (a.getString("name") == ASSET) return Update(
                v, a.getString("browser_download_url"), a.getLong("size"),
                a.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
            )
        }
        return null
    }

    fun isNewer(a: String, b: String): Boolean {
        fun parts(s: String) = s.split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a); val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }

    /** Скачивает установщик и проверяет, что он скачан целиком и без искажений. */
    fun download(u: Update, onPercent: (Int) -> Unit): File {
        val dir = File(Settings.dir, "update").apply { deleteRecursively(); mkdirs() }
        val f = File(dir, ASSET)
        val sha = MessageDigest.getInstance("SHA-256")
        val c = open(u.url)
        try {
            if (c.responseCode != 200) throw IOException("GitHub: ${c.responseCode}")
            var done = 0L; var shown = -1
            c.inputStream.use { input ->
                f.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n); sha.update(buf, 0, n)
                        done += n
                        val pct = (done * 100 / u.size.coerceAtLeast(1)).toInt().coerceAtMost(100)
                        if (pct != shown) { shown = pct; onPercent(pct) }
                    }
                }
            }
            if (done != u.size) throw IOException("size $done / ${u.size}")
            val hex = sha.digest().joinToString("") { "%02x".format(it) }
            if (u.sha256 != null && !hex.equals(u.sha256, true)) throw IOException("SHA-256")
            return f
        } catch (e: Exception) {
            f.delete(); throw e
        } finally { c.disconnect() }
    }

    /**
     * Запускает установку и сразу после неё — новую версию. После вызова программу надо закрыть.
     * Пути передаются через окружение, чтобы кириллица в имени пользователя не исказилась.
     */
    fun install(setup: File) {
        val cmd = File(setup.parentFile, "update.cmd")
        cmd.writeText(
            listOf(
                "@echo off",
                "ping -n 4 127.0.0.1 >nul",
                "start \"\" /wait \"%SF_SETUP%\" /passive",
                "if exist \"%SF_APP%\" start \"\" \"%SF_APP%\"",
            ).joinToString("\r\n", postfix = "\r\n"),
        )
        ProcessBuilder("cmd.exe", "/c", "update.cmd").directory(setup.parentFile).apply {
            environment()["SF_SETUP"] = setup.absolutePath
            environment()["SF_APP"] = appExe ?: ""
            redirectErrorStream(true)
            redirectOutput(ProcessBuilder.Redirect.DISCARD)
        }.start()
    }
}
