package app.nasphotosync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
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

/**
 * Копирование, запущенное кнопкой. Работает как foreground-задача с уведомлением,
 * поэтому не обрывается, если свернуть приложение или выключить экран.
 */
class CopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {
        const val UNIQUE = "copy-from-nas"
        const val P_DONE = "done"
        const val P_TOTAL = "total"
        const val P_FILE = "file"
        const val P_ERRORS = "errors"
        const val P_MESSAGE = "message"

        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1
        /** Оставляем на телефоне минимум 1 ГБ свободного места. */
        private const val MIN_FREE = 1L shl 30

        fun start(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<CopyWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(UNIQUE, ExistingWorkPolicy.KEEP, req)
        }

        fun stop(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE)
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = foregroundInfo("Подготовка…", 0, 0)

    private fun foregroundInfo(text: String, done: Int, total: Int): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Копирование с NAS", NotificationManager.IMPORTANCE_LOW)
        )
        val n = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Копирование с NAS")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel, "Стоп",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id)
            )
            .build()
        return ForegroundInfo(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        val cfg = ConfigStore.load(ctx)
        cfg.validate()?.let {
            AppLog.add(ctx, "Ошибка настроек: $it")
            return@withContext Result.failure(workDataOf(P_MESSAGE to "Ошибка настроек: $it"))
        }
        setForeground(foregroundInfo("Поиск новых файлов…", 0, 0))

        val db = SyncDb(ctx)
        var copied = 0
        var errors = 0
        var total = 0
        var stopReason: String? = null
        try {
            SmbSource(cfg).use { src ->
                val scan = Scanner.scan(src, cfg, db) { isStopped }
                val files = scan.newFiles
                total = files.size
                AppLog.add(ctx, "Копирование: ${files.size} файлов, ${formatBytes(scan.newBytes)}")

                for ((i, f) in files.withIndex()) {
                    if (isStopped) break
                    val free = Storage.freeBytes()
                    if (free - f.size < MIN_FREE) {
                        stopReason = "мало места на телефоне (свободно ${formatBytes(free)})"
                        break
                    }
                    setProgress(workDataOf(P_DONE to i, P_TOTAL to files.size, P_FILE to f.name, P_ERRORS to errors))
                    setForeground(foregroundInfo("${i + 1} из ${files.size}: ${f.name}", i, files.size))
                    try {
                        val uri = src.read(f.path) { input ->
                            MediaStoreWriter.save(ctx, Config.TARGET_DIR, f, input)
                        }
                        db.mark(f, uri.toString())
                        copied++
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors++
                        AppLog.add(ctx, "Ошибка: ${f.path}: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
        } catch (e: CancellationException) {
            AppLog.add(ctx, "Остановлено. Скопировано $copied из $total")
            throw e
        } catch (e: Exception) {
            val msg = "Ошибка подключения: ${e.message ?: e.javaClass.simpleName}"
            AppLog.add(ctx, msg)
            return@withContext Result.failure(
                workDataOf(P_DONE to copied, P_TOTAL to total, P_ERRORS to errors, P_MESSAGE to msg)
            )
        } finally {
            db.close()
        }

        val summary = buildString {
            append("Скопировано $copied из $total")
            if (errors > 0) append(", ошибок: $errors")
            stopReason?.let { append(". Остановлено: $it") }
        }
        AppLog.add(ctx, summary)
        Result.success(workDataOf(P_DONE to copied, P_TOTAL to total, P_ERRORS to errors, P_MESSAGE to summary))
    }
}
