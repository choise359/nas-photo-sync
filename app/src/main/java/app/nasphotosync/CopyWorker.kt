package app.nasphotosync

import android.content.Context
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

/**
 * Синхронизация фото с NAS или с телефона-источника в DCIM/Camera, запущенная кнопкой.
 * Работает как foreground-задача с уведомлением, поэтому не обрывается при выключенном экране.
 */
class CopyWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    companion object {

        /** [queue] — если копирование уже идёт, выполнить после него (для расписания). */
        fun start(ctx: Context, source: String, queue: Boolean = false) {
            val req = OneTimeWorkRequestBuilder<CopyWorker>()
                .setInputData(workDataOf(CopyKeys.IN_SOURCE to source))
                // В очередь ставим обычной задачей: срочную (expedited) лучше не сцеплять с другими
                .apply { if (!queue) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(CopyKeys.UNIQUE,
                if (queue) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.KEEP, req)
        }

        fun stop(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(CopyKeys.UNIQUE)
        }
    }

    private val kind = inputData.getString(CopyKeys.IN_SOURCE) ?: Prefs.SRC_NAS
    private val notifier = CopyNotifier(ctx, id, str(R.string.notif_copy_title, Sources.from(kind)))

    override suspend fun getForegroundInfo(): ForegroundInfo = notifier.foreground(str(R.string.notif_preparing))

    override suspend fun doWork(): Result = try {
        work()
    } finally {
        notifier.close()
    }

    private suspend fun work(): Result = withContext(Dispatchers.IO) {
        val ctx = applicationContext
        // Ночной запуск идёт из фона: там Android может не дать показать уведомление-службу,
        // тогда просто копируем как обычная фоновая задача.
        runCatching { setForeground(getForegroundInfo()) }

        val db = SyncDb(ctx)
        val copied = AtomicInteger(0)
        var progress: CopyProgress? = null
        var stopReason: String? = null

        try {
            val (src, startDate) = Sources.open(ctx, kind)
            src.use {
                if (src is SmbSource) runCatching { AppLog.add(ctx, src.info()) }
                // Обычно список уже есть с экрана «Найти новые»; проверяем заново, только если его нет.
                val files = ScanCache.take(ctx, kind)?.let { cached ->
                    val done = db.copiedKeys()
                    cached.filter { it.key !in done }
                } ?: run {
                    notifier.show(str(R.string.notif_scanning))
                    Scanner.scan(src, kind, startDate, db) { isStopped }.newFiles
                }
                val newBytes = files.sumOf { it.size }
                val p = CopyProgress(this@CopyWorker, notifier, files.size, newBytes)
                progress = p
                AppLog.add(ctx, str(R.string.log_copy_start, Sources.from(kind), qty(R.plurals.files, files.size), formatBytes(newBytes)))

                // Качаем по 3 файла сразу: один поток не загружает сеть полностью.
                val parallel = 3
                val next = AtomicInteger(0)
                val lock = Any()
                // Место считаем по ещё не записанной части файлов в работе: записанное уже вычтено из free.
                var inFlightLeft = 0L
                coroutineScope {
                    repeat(parallel) {
                        launch {
                            while (!isStopped) {
                                val i = next.getAndIncrement()
                                if (i >= files.size) break
                                val f = files[i]
                                val room = synchronized(lock) {
                                    if (stopReason != null) return@synchronized false
                                    val free = Storage.freeBytes()
                                    if (free - inFlightLeft - f.size < Storage.RESERVE) {
                                        stopReason = str(R.string.stop_low_space, formatBytes(free))
                                        false
                                    } else {
                                        inFlightLeft += f.size; true
                                    }
                                }
                                if (!room) break
                                p.startFile(i, f.name)
                                (src as? PhoneSource)?.progressHint?.set("${i + 1}/${files.size}")
                                var sent = 0L
                                try {
                                    val uri = src.read(f) { input ->
                                        MediaStoreWriter.save(ctx, Prefs.TARGET_DIR, f, CountingStream(input) { n ->
                                            sent += n
                                            synchronized(lock) { inFlightLeft -= n }
                                            p.onBytes(n)
                                        })
                                    }
                                    db.mark(f, uri.toString())
                                    copied.incrementAndGet()
                                    p.fileCopied()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    p.skipFile(sent, f.size)
                                    AppLog.add(ctx, str(R.string.log_file_error, f.name, e.message ?: e.javaClass.simpleName))
                                } finally {
                                    synchronized(lock) { inFlightLeft -= (f.size - sent) }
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
            val msg = str(R.string.err_connect, Sources.to(kind), e.message ?: e.javaClass.simpleName)
            AppLog.add(ctx, msg)
            return@withContext Result.failure(workDataOf(CopyKeys.MESSAGE to msg))
        } finally {
            db.close()
        }

        val total = progress?.total ?: 0
        val errors = progress?.errors ?: 0
        if (isStopped) AppLog.add(ctx, str(R.string.log_stopped, copied.get(), total))
        val summary = copySummary(Sources.from(kind), copied.get(), total, errors)
        AppLog.add(ctx, summary + (stopReason?.let { ". $it" } ?: ""))
        if (!isStopped && stopReason == null && errors == 0) Prefs.setLastCopy(ctx, kind, copied.get())
        Result.success(
            workDataOf(
                CopyKeys.DONE to copied.get(), CopyKeys.TOTAL to total, CopyKeys.ERRORS to errors,
                CopyKeys.MESSAGE to summary, CopyKeys.STOP_REASON to stopReason,
            )
        )
    }
}
