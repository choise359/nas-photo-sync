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
    private const val UNIQUE_NAS = "auto-sync-nas"
    const val IN_KIND = "kind"

    /** Два независимых расписания: копирование с телефона и копирование с NAS. */
    fun apply(ctx: Context) {
        schedule(ctx, UNIQUE, Prefs.SRC_PHONE, Prefs.autoSync(ctx), Prefs.autoSyncTime(ctx))
        schedule(ctx, UNIQUE_NAS, Prefs.SRC_NAS, Prefs.autoSyncNas(ctx), Prefs.autoSyncNasTime(ctx))
    }

    private fun schedule(ctx: Context, unique: String, kind: String, on: Boolean, minutes: Int) {
        val wm = WorkManager.getInstance(ctx)
        if (!on || Prefs.mode(ctx) != Prefs.MODE_RECEIVER) {
            wm.cancelUniqueWork(unique); return
        }
        val req = PeriodicWorkRequestBuilder<AutoSyncWorker>(24, TimeUnit.HOURS) // без «окна»: первый запуск ровно в выбранное время
            .setInitialDelay(delayToNext(minutes), TimeUnit.MILLISECONDS)
            .setInputData(androidx.work.workDataOf(IN_KIND to kind))
            .setConstraints(
                Constraints.Builder()
                    .setRequiresCharging(true)
                    .setRequiredNetworkType(NetworkType.UNMETERED) // Wi‑Fi
                    .build()
            )
            .build()
        // Новое время вступает в силу сразу
        wm.enqueueUniquePeriodicWork(unique, ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE, req)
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
        val kind = inputData.getString(AutoSync.IN_KIND) ?: Prefs.SRC_PHONE
        AppLog.add(applicationContext, str(R.string.log_autosync_start) + ": " + Sources.from(kind))
        // С телефона — само разбудит источник по Bluetooth. Если уже идёт другое копирование,
        // это встанет в очередь после него, а не пропадёт.
        CopyWorker.start(applicationContext, kind, queue = true)
        return Result.success()
    }
}
