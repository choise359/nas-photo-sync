package app.nasphotosync

import android.content.Context
import android.net.Uri
import android.webkit.MimeTypeMap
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Режим «Файлы»: копирует выбранные на NAS файлы и папки (со всей структурой)
 * в папку телефона, выбранную через системный диалог. Совпадающие файлы заменяются.
 * Ничего не запоминает. Работает под тем же именем, что и синхронизация, —
 * одновременно идёт только одно копирование, а главный экран показывает прогресс.
 */
class FileCopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    data class Pick(val path: String, val isDir: Boolean, val size: Long)

    companion object {
        /** Сколько файлов копировать одновременно. */
        private const val PARALLEL = 3
        private const val SELECTION_FILE = "files-selection.json"
        private const val IN_TREE = "tree"

        fun start(ctx: Context, picks: List<Pick>, tree: Uri) {
            val arr = JSONArray()
            picks.forEach { arr.put(JSONObject().put("path", it.path).put("dir", it.isDir).put("size", it.size)) }
            File(ctx.filesDir, SELECTION_FILE).writeText(arr.toString())
            val req = OneTimeWorkRequestBuilder<FileCopyWorker>()
                .setInputData(workDataOf(IN_TREE to tree.toString(), CopyKeys.IN_SOURCE to Prefs.SRC_FILES))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(CopyKeys.UNIQUE, ExistingWorkPolicy.KEEP, req)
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

    private val notifier = CopyNotifier(ctx, id, str(R.string.notif_files_title))

    override suspend fun getForegroundInfo(): ForegroundInfo = notifier.foreground(str(R.string.notif_preparing))

    override suspend fun doWork(): Result = try {
        work()
    } finally {
        notifier.close()
    }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        setForeground(getForegroundInfo())

        val tree = inputData.getString(IN_TREE)?.let { Uri.parse(it) }
        val root = tree?.let { DocumentFile.fromTreeUri(ctx, it) }
        if (root == null || !root.canWrite()) {
            val msg = str(R.string.err_no_folder_access)
            AppLog.add(ctx, msg)
            return@withContext Result.failure(workDataOf(CopyKeys.MESSAGE to msg))
        }
        val dest = Destination(ctx, root)

        val copied = AtomicInteger(0)
        var progress: CopyProgress? = null
        var stopReason: String? = null
        try {
            val picks = readPicks(ctx)
            SmbBrowser(Prefs.nas(ctx)).use { nas ->
                runCatching { AppLog.add(ctx, nas.info()) }
                notifier.show(str(R.string.notif_counting))
                val tasks = expand(nas, picks)
                val p = CopyProgress(this@FileCopyWorker, notifier, tasks.size, tasks.sumOf { it.size })
                progress = p
                AppLog.add(ctx, str(R.string.log_files_start, root.name ?: "", qty(R.plurals.files, tasks.size), formatBytes(p.totalBytes)))

                // Качаем по 3 файла сразу: пока один ждёт сеть, другой пишется на телефон.
                val next = AtomicInteger(0)
                val lock = Any()
                var inFlightLeft = 0L
                coroutineScope {
                    repeat(PARALLEL) {
                        launch {
                            while (!isStopped) {
                                val i = next.getAndIncrement()
                                if (i >= tasks.size) break
                                val t = tasks[i]
                                val room = synchronized(lock) {
                                    if (stopReason != null) return@synchronized false
                                    val free = Storage.freeBytes()
                                    if (free - inFlightLeft - t.size < Storage.RESERVE) {
                                        stopReason = str(R.string.stop_low_space, formatBytes(free))
                                        false
                                    } else {
                                        inFlightLeft += t.size; true
                                    }
                                }
                                if (!room) break
                                p.startFile(i, t.name)
                                var sent = 0L
                                var target: DocumentFile? = null
                                try {
                                    val f = dest.file(t.relDir, t.name)
                                    target = f
                                    // "wt": если файл уже был, он перезаписывается целиком.
                                    val out = ctx.contentResolver.openOutputStream(f.uri, "wt")
                                        ?: throw IOException(str(R.string.err_open_write))
                                    out.use { o ->
                                        nas.read(t.remote) { input ->
                                            CountingStream(input) { n ->
                                                sent += n
                                                synchronized(lock) { inFlightLeft -= n }
                                                p.onBytes(n)
                                            }.copyTo(o, 256 * 1024)
                                        }
                                    }
                                    copied.incrementAndGet()
                                    p.fileCopied()
                                } catch (e: CancellationException) {
                                    if (sent > 0) runCatching { target?.delete() }
                                    throw e
                                } catch (e: Exception) {
                                    // Недописанный файл не оставляем.
                                    if (sent > 0) runCatching { target?.delete() }
                                    p.skipFile(sent, t.size)
                                    AppLog.add(ctx, str(R.string.log_file_error, t.remote, e.message ?: e.javaClass.simpleName))
                                } finally {
                                    synchronized(lock) { inFlightLeft -= (t.size - sent) }
                                }
                            }
                        }
                    }
                }
                p.logAverage(ctx)
            }
        } catch (e: CancellationException) {
            AppLog.add(ctx, str(R.string.log_stopped, copied.get(), progress?.total ?: 0))
            throw e
        } catch (e: Exception) {
            val msg = str(R.string.err_connect, str(R.string.to_nas), e.message ?: e.javaClass.simpleName)
            AppLog.add(ctx, msg)
            return@withContext Result.failure(workDataOf(CopyKeys.MESSAGE to msg))
        }

        val total = progress?.total ?: 0
        val errors = progress?.errors ?: 0
        if (isStopped) AppLog.add(ctx, str(R.string.log_stopped, copied.get(), total))
        val summary = copySummary(str(R.string.from_nas), copied.get(), total, errors)
        AppLog.add(ctx, summary + (stopReason?.let { ". $it" } ?: ""))
        if (!isStopped && stopReason == null && errors == 0) Prefs.setLastCopy(ctx, Prefs.SRC_FILES, copied.get())
        Result.success(
            workDataOf(
                CopyKeys.DONE to copied.get(), CopyKeys.TOTAL to total, CopyKeys.ERRORS to errors,
                CopyKeys.MESSAGE to summary, CopyKeys.STOP_REASON to stopReason,
            )
        )
    }

    /** Разворачивает выбранные папки в список файлов с сохранением структуры. */
    private fun expand(nas: SmbBrowser, picks: List<Pick>): List<Task> {
        val tasks = ArrayList<Task>()
        // Выбранные файлы и папки ложатся в одну папку: одинаковые имена из разных мест
        // не должны затирать друг друга, поэтому второе получает « (2)» и т.д.
        val used = HashSet<String>()
        fun unique(name: String): String {
            if (used.add(name.lowercase())) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            var i = 2
            while (true) {
                val candidate = name.substring(0, dot) + " ($i)" + name.substring(dot)
                if (used.add(candidate.lowercase())) return candidate
                i++
            }
        }
        for (p in picks) {
            if (isStopped) break
            if (!p.isDir) {
                tasks.add(Task(p.path, emptyList(), unique(p.path.substringAfterLast('/')), p.size))
            } else {
                val base = p.path.trimEnd('/')
                val top = unique(base.substringAfterLast('/'))
                nas.walk(base, { isStopped }) { item ->
                    val inside = item.path.removePrefix("$base/").split('/')
                    tasks.add(Task(item.path, listOf(top) + inside.dropLast(1), item.name, item.size))
                }
            }
        }
        return tasks
    }

    /** Папка назначения (SAF): создаёт подпапки и находит уже существующие файлы, с кэшем. */
    private class Destination(private val ctx: Context, private val root: DocumentFile) {
        private val dirs = HashMap<String, DocumentFile>().apply { put("", root) }
        private val children = HashMap<String, MutableMap<String, DocumentFile>>()

        private fun childrenOf(key: String, dir: DocumentFile) = children.getOrPut(key) {
            dir.listFiles().filter { it.name != null }.associateByTo(HashMap()) { it.name!!.lowercase() }
        }

        private fun dir(rel: List<String>): DocumentFile {
            var key = ""
            var cur = root
            for (part in rel) {
                val next = if (key.isEmpty()) part else "$key/$part"
                val parentKey = key
                val parent = cur
                cur = dirs.getOrPut(next) {
                    val existing = childrenOf(parentKey, parent)[part.lowercase()]
                    if (existing != null && existing.isDirectory) existing
                    else (parent.createDirectory(part) ?: throw IOException(str(R.string.err_create_folder, part)))
                        .also { childrenOf(parentKey, parent)[part.lowercase()] = it }
                }
                key = next
            }
            return cur
        }

        @Synchronized
        fun file(rel: List<String>, name: String): DocumentFile {
            val d = dir(rel)
            val key = rel.joinToString("/")
            val existing = childrenOf(key, d)[name.lowercase()]
            if (existing != null && existing.isFile) return existing
            return (d.createFile(mime(name), name) ?: throw IOException(str(R.string.err_create_file)))
                .also { childrenOf(key, d)[name.lowercase()] = it }
        }

        /**
         * Временный файл ".имя.syncfile-part": пишем в него, а настоящее имя даём только целиком
         * скачанному файлу. Если приложение убьют посреди файла, обрезка под настоящим именем не будет.
         */
        private fun mime(name: String): String =
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
                ?: "application/octet-stream"
    }
}
