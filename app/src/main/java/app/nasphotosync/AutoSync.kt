package app.nasphotosync

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * Ночная синхронизация на получателе: раз в сутки, на зарядке и в Wi‑Fi,
 * будит телефон-источник по Bluetooth и копирует новые фото.
 */
object AutoSync {
    private const val UNIQUE = "auto-sync"

    fun apply(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        if (!Prefs.autoSync(ctx) || Prefs.mode(ctx) != Prefs.MODE_RECEIVER) {
            wm.cancelUniqueWork(UNIQUE); return
        }
        val req = PeriodicWorkRequestBuilder<AutoSyncWorker>(24, TimeUnit.HOURS) // без «окна»: первый запуск ровно в выбранное время
            .setInitialDelay(delayToNext(Prefs.autoSyncTime(ctx)), TimeUnit.MILLISECONDS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiredNetworkType(NetworkType.UNMETERED) // Wi‑Fi
                    .build()
            )
            .build()
        // Новое время вступает в силу сразу
        wm.enqueueUniquePeriodicWork(UNIQUE, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req)
    }

    /** Сколько миллисекунд до ближайшего [minutes] (минуты от полуночи). */
    private fun delayToNext(minutes: Int): Long {
        val now = Calendar.getInstance()
        val at = (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, minutes / 60); set(Calendar.MINUTE, minutes % 60)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (!after(now)) add(Calendar.DAY_OF_MONTH, 1)
        }
        return at.timeInMillis - now.timeInMillis
    }

    /** Когда следующий запуск (мс от 1970) или 0, если ночная синхронизация выключена. Шлём источнику. */
    fun nextRunAt(ctx: Context): Long =
        if (Prefs.autoSync(ctx) && Prefs.mode(ctx) == Prefs.MODE_RECEIVER)
            System.currentTimeMillis() + delayToNext(Prefs.autoSyncTime(ctx)) else 0L

    fun timeLabel(minutes: Int) = "%d:%02d".format(minutes / 60, minutes % 60)
}

class AutoSyncWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        AppLog.add(applicationContext, str(R.string.log_autosync_start))
        // Копирование с телефона: само разбудит источник по Bluetooth, если раздача выключена
        CopyWorker.start(applicationContext, Prefs.SRC_PHONE)
        return Result.success()
    }
}
