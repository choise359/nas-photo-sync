package app.nasphotosync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.SystemClock
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.documentfile.provider.DocumentFile
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Режим «Файлы»: копирует выбранные на NAS файлы и папки (со всей структурой)
 * в папку телефона, выбранную через системный диалог. Совпадающие файлы заменяются.
 * Ничего не запоминает. Работает под тем же именем, что и синхронизация, —
 * одновременно идёт только одно копирование, а главный экран показывает прогресс.
 */
class FileCopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    data class Pick(val path: String, val isDir: Boolean, val size: Long)

    companion object {
        private const val SELECTION_FILE = "files-selection.json"
        private const val IN_TREE = "tree"
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1

        fun start(ctx: Context, picks: List<Pick>, tree: Uri) {
            val arr = JSONArray()
            picks.forEach { arr.put(JSONObject().put("path", it.path).put("dir", it.isDir).put("size", it.size)) }
            File(ctx.filesDir, SELECTION_FILE).writeText(arr.toString())
            val req = OneTimeWorkRequestBuilder<FileCopyWorker>()
                .setInputData(workDataOf(IN_TREE to tree.toString(), CopyWorker.IN_SOURCE to Prefs.SRC_FILES))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(CopyWorker.UNIQUE, ExistingWorkPolicy.KEEP, req)
        }

        private fun readPicks(ctx: Context): List<Pick> {
            val arr = JSONArray(File(ctx.filesDir, SELECTION_FILE).readText())
            return (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Pick(o.getString("path"), o.getBoolean("dir"), o.optLong("size"))
            }
        }
    }

    /** Файл для копирования: откуда на NAS и в какую подпапку назначения. */
    private class Task(val remote: String, val relDir: List<String>, val name: String, val size: Long)

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIF_ID, notification("Подготовка…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(text: String, done: Int, total: Int): Notification {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Копирование фото", NotificationManager.IMPORTANCE_LOW))
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SyncFile: копирование файлов с NAS")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "Стоп",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
            )
            .build()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        setForeground(getForegroundInfo())
        val nm = ctx.getSystemService(NotificationManager::class.java)

        val tree = inputData.getString(IN_TREE)?.let { Uri.parse(it) }
        val root = tree?.let { DocumentFile.fromTreeUri(ctx, it) }
        if (root == null || !root.canWrite()) {
            val msg = "Нет доступа к папке на телефоне. Выбери её заново."
            AppLog.add(ctx, msg)
            return@withContext Result.failure(workDataOf(CopyWorker.P_MESSAGE to msg))
        }
        val rootDir: DocumentFile = root

        var copied = 0
        var errors = 0
        var total = 0
        try {
            val picks = readPicks(ctx)
            SmbBrowser(Prefs.nas(ctx)).use { nas ->
                nm.notify(NOTIF_ID, notification("Считаю файлы…", 0, 0))

                // 1. Разворачиваем выбранные папки в список файлов
                val tasks = ArrayList<Task>()
                for (p in picks) {
                    if (isStopped) break
                    if (!p.isDir) {
                        tasks.add(Task(p.path, emptyList(), p.path.substringAfterLast('/'), p.size))
                    } else {
                        val base = p.path.trimEnd('/')
                        val top = base.substringAfterLast('/')
                        nas.walk(base, { isStopped }) { item ->
                            val inside = item.path.removePrefix("$base/").split('/')
                            tasks.add(Task(item.path, listOf(top) + inside.dropLast(1), item.name, item.size))
                        }
                    }
                }
                total = tasks.size
                val totalBytes = tasks.sumOf { it.size }
                AppLog.add(ctx, "Файлы с NAS → ${rootDir.name}: $total ${filesWord(total)}, ${formatBytes(totalBytes)}")

                // 2. Копируем
                val dirs = HashMap<String, DocumentFile>()
                val children = HashMap<String, MutableMap<String, DocumentFile>>()
                dirs[""] = rootDir

                fun dirFor(rel: List<String>): DocumentFile {
                    var key = ""
                    var cur = rootDir
                    for (part in rel) {
                        val next = if (key.isEmpty()) part else "$key/$part"
                        cur = dirs.getOrPut(next) {
                            val existing = childrenOf(children, key, cur)[part.lowercase()]
                            if (existing != null && existing.isDirectory) existing
                            else (cur.createDirectory(part) ?: throw IOException("не удалось создать папку $part"))
                                .also { childrenOf(children, key, cur)[part.lowercase()] = it }
                        }
                        key = next
                    }
                    return cur
                }

                var bytesDone = 0L
                var lastTick = SystemClock.elapsedRealtime()
                var lastBytes = 0L
                var speed = 0.0
                var index = 0
                var currentName = ""

                fun publish() {
                    setProgressAsync(
                        workDataOf(
                            CopyWorker.P_DONE to index, CopyWorker.P_TOTAL to total, CopyWorker.P_FILE to currentName,
                            CopyWorker.P_ERRORS to errors, CopyWorker.P_BYTES to bytesDone,
                            CopyWorker.P_TOTAL_BYTES to totalBytes, CopyWorker.P_SPEED to speed.toLong(),
                        )
                    )
                    val pct = if (totalBytes > 0) (bytesDone * 1000 / totalBytes).toInt() else 0
                    val speedText = if (speed > 0) " · ${formatBytes(speed.toLong())}/с" else ""
                    nm.notify(NOTIF_ID, notification("${index + 1} из $total: $currentName\n${formatBytes(bytesDone)} из ${formatBytes(totalBytes)}$speedText", pct, 1000))
                }

                fun onBytes(n: Int) {
                    bytesDone += n
                    val t = SystemClock.elapsedRealtime()
                    val dt = t - lastTick
                    if (dt >= 1000) {
                        val inst = (bytesDone - lastBytes) * 1000.0 / dt
                        speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
                        lastTick = t
                        lastBytes = bytesDone
                        publish()
                    }
                }

                for ((i, t) in tasks.withIndex()) {
                    if (isStopped) break
                    index = i
                    currentName = t.name
                    publish()
                    val before = bytesDone
                    try {
                        val dir = dirFor(t.relDir)
                        val key = t.relDir.joinToString("/")
                        val existing = childrenOf(children, key, dir)[t.name.lowercase()]
                        val target = if (existing != null && existing.isFile) existing
                        else (dir.createFile(mimeOf(t.name), t.name) ?: throw IOException("не удалось создать файл"))
                            .also { childrenOf(children, key, dir)[t.name.lowercase()] = it }
                        // "wt": если файл уже был, он перезаписывается целиком.
                        val out = ctx.contentResolver.openOutputStream(target.uri, "wt")
                            ?: throw IOException("не удалось открыть файл на запись")
                        out.use { o -> nas.read(t.remote) { input -> Counting(input, ::onBytes).copyTo(o, 256 * 1024) } }
                        copied++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors++
                        bytesDone = before + t.size
                        AppLog.add(ctx, "Ошибка: ${t.remote}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
        } catch (e: CancellationException) {
            AppLog.add(ctx, "Остановлено. Скопировано $copied из $total")
            throw e
        } catch (e: Exception) {
            val msg = "Ошибка подключения к NAS: ${e.message ?: e.javaClass.simpleName}"
            AppLog.add(ctx, msg)
            return@withContext Result.failure(
                workDataOf(CopyWorker.P_DONE to copied, CopyWorker.P_TOTAL to total, CopyWorker.P_MESSAGE to msg)
            )
        }

        if (isStopped) AppLog.add(ctx, "Остановлено. Скопировано $copied из $total")
        val summary = "Скопировано с NAS: $copied из $total" + if (errors > 0) ", ошибок: $errors" else ""
        AppLog.add(ctx, summary)
        Result.success(
            workDataOf(CopyWorker.P_DONE to copied, CopyWorker.P_TOTAL to total, CopyWorker.P_ERRORS to errors, CopyWorker.P_MESSAGE to summary)
        )
    }

    private fun childrenOf(
        cache: HashMap<String, MutableMap<String, DocumentFile>>, key: String, dir: DocumentFile,
    ): MutableMap<String, DocumentFile> = cache.getOrPut(key) {
        dir.listFiles().filter { it.name != null }.associateByTo(HashMap()) { it.name!!.lowercase() }
    }

    private fun mimeOf(name: String): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: "application/octet-stream"
}

private class Counting(input: InputStream, private val onBytes: (Int) -> Unit) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) onBytes(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) onBytes(it) }
}
