package app.nasphotosync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.SystemClock
import androidx.core.app.NotificationCompat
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
import java.io.FilterInputStream
import java.io.InputStream

/**
 * Копирование, запущенное кнопкой. Работает как foreground-задача с уведомлением,
 * поэтому не обрывается, если свернуть приложение или выключить экран.
 */
class CopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val UNIQUE = "copy-from-nas"
        const val IN_SOURCE = "source"

        const val P_DONE = "done"
        const val P_TOTAL = "total"
        const val P_FILE = "file"
        const val P_ERRORS = "errors"
        const val P_BYTES = "bytes"
        const val P_TOTAL_BYTES = "totalBytes"
        const val P_SPEED = "speed"
        const val P_MESSAGE = "message"

        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1
        /** Оставляем на телефоне минимум 1 ГБ свободного места. */
        private const val MIN_FREE = 1L shl 30

        fun start(ctx: Context, source: String) {
            val req = OneTimeWorkRequestBuilder<CopyWorker>()
                .setInputData(workDataOf(IN_SOURCE to source))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, req)
        }

        fun stop(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE)
        }
    }

    private val kindIn = inputData.getString(IN_SOURCE) ?: Prefs.SRC_NAS

    override suspend fun getForegroundInfo(): ForegroundInfo =
        ForegroundInfo(NOTIF_ID, notification("Подготовка…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun notification(text: String, done: Int, total: Int): Notification {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Копирование фото", NotificationManager.IMPORTANCE_LOW)
        )
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("SyncFile: копирование ${Sources.from(kindIn)}")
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
        val kind = inputData.getString(IN_SOURCE) ?: Prefs.SRC_NAS
        setForeground(getForegroundInfo())

        val nm = ctx.getSystemService(NotificationManager::class.java)
        val db = SyncDb(ctx)
        var copied = 0
        var errors = 0
        var total = 0
        var stopReason: String? = null

        try {
            val (src, startDate) = Sources.open(ctx, kind)
            src.use {
                nm.notify(NOTIF_ID, notification("Поиск новых файлов…", 0, 0))
                val scan = Scanner.scan(src, kind, startDate, db) { isStopped }
                val files = scan.newFiles
                total = files.size
                val totalBytes = scan.newBytes
                AppLog.add(ctx, "Копирование ${Sources.from(kind)}: ${files.size} файлов, ${formatBytes(totalBytes)}")

                // Счётчики для скорости
                var bytesDone = 0L
                var lastTick = SystemClock.elapsedRealtime()
                var lastBytes = 0L
                var speed = 0.0 // байт/с, сглаженная
                var index = 0
                var currentName = ""

                fun publish() {
                    setProgressAsync(
                        workDataOf(
                            P_DONE to index, P_TOTAL to total, P_FILE to currentName, P_ERRORS to errors,
                            P_BYTES to bytesDone, P_TOTAL_BYTES to totalBytes, P_SPEED to speed.toLong(),
                        )
                    )
                    val pct = if (totalBytes > 0) (bytesDone * 1000 / totalBytes).toInt() else 0
                    val speedText = if (speed > 0) " · ${formatBytes(speed.toLong())}/с" else ""
                    nm.notify(
                        NOTIF_ID,
                        notification("${index + 1} из $total: $currentName\n${formatBytes(bytesDone)} из ${formatBytes(totalBytes)}$speedText", pct, 1000)
                    )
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

                for ((i, f) in files.withIndex()) {
                    if (isStopped) break
                    val free = Storage.freeBytes()
                    if (free - f.size < MIN_FREE) {
                        stopReason = "мало места на телефоне (свободно ${formatBytes(free)})"
                        break
                    }
                    index = i
                    currentName = f.name
                    publish()
                    val before = bytesDone
                    (src as? PhoneSource)?.progressHint = "${i + 1}/${files.size}"
                    try {
                        val uri = src.read(f) { input ->
                            MediaStoreWriter.save(ctx, Prefs.TARGET_DIR, f, CountingStream(input, ::onBytes))
                        }
                        db.mark(f, uri.toString())
                        copied++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors++
                        bytesDone = before + f.size // чтобы общий прогресс не «застревал»
                        AppLog.add(ctx, "Ошибка: ${f.name}: ${e.message ?: e.javaClass.simpleName}")
                    }
                    if (isStopped) break
                }
            }
        } catch (e: CancellationException) {
            AppLog.add(ctx, "Остановлено. Скопировано $copied из $total")
            throw e
        } catch (e: Exception) {
            val msg = "Ошибка подключения ${Sources.to(kind)}: ${e.message ?: e.javaClass.simpleName}"
            AppLog.add(ctx, msg)
            return@withContext Result.failure(
                workDataOf(P_DONE to copied, P_TOTAL to total, P_ERRORS to errors, P_MESSAGE to msg)
            )
        } finally {
            db.close()
        }

        if (isStopped) AppLog.add(ctx, "Остановлено. Скопировано $copied из $total")
        val summary = buildString {
            append("Скопировано ${Sources.from(kind)}: $copied из $total")
            if (errors > 0) append(", ошибок: $errors")
            stopReason?.let { append(". Остановлено: $it") }
        }
        AppLog.add(ctx, summary)
        Result.success(workDataOf(P_DONE to copied, P_TOTAL to total, P_ERRORS to errors, P_MESSAGE to summary))
    }
}

/** Поток, который сообщает, сколько байт прочитано: для подсчёта скорости. */
private class CountingStream(input: InputStream, private val onBytes: (Int) -> Unit) : FilterInputStream(input) {
    override fun read(): Int {
        val b = super.read()
        if (b >= 0) onBytes(1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) onBytes(n)
        return n
    }
}
