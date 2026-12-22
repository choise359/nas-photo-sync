package app.nasphotosync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import androidx.work.ListenableWorker
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID

/** Копирование остановлено посреди файла. Недописанный файл удаляется. */
class CopyStoppedException : kotlinx.coroutines.CancellationException("stopped")

/** Общие ключи прогресса и результата для обоих копировщиков. */
object CopyKeys {
    const val UNIQUE = "copy-from-nas"
    const val IN_SOURCE = "source"

    const val DONE = "done"
    /** Сколько файлов уже скопировано целиком (для итога после «Стоп»). */
    const val COPIED = "copied"
    const val TOTAL = "total"
    const val FILE = "file"
    const val ERRORS = "errors"
    const val BYTES = "bytes"
    const val TOTAL_BYTES = "totalBytes"
    const val SPEED = "speed"
    const val MESSAGE = "message"
    /** Почему копирование остановилось само (например, мало места). */
    const val STOP_REASON = "stopReason"
}

/** Уведомление копирования: одно на оба копировщика, канал «Копирование». */
class CopyNotifier(private val ctx: Context, private val workId: UUID, private val title: String) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, str(R.string.channel_copy), NotificationManager.IMPORTANCE_LOW)
        )
    }

    fun build(text: String, done: Int, total: Int): Notification =
        NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total, done, total == 0)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel, str(R.string.action_stop),
                WorkManager.getInstance(ctx).createCancelPendingIntent(workId)
            )
            .build()

    fun foreground(text: String) =
        ForegroundInfo(NOTIF_ID, build(text, 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    @Volatile private var closed = false

    fun show(text: String, done: Int = 0, total: Int = 0) {
        // После остановки уведомление больше не возвращаем
        if (!closed) nm.notify(NOTIF_ID, build(text, done, total))
    }

    /** Копирование закончилось или остановлено: убрать уведомление и больше его не показывать. */
    fun close() {
        closed = true
        nm.cancel(NOTIF_ID)
    }

    companion object {
        private const val CHANNEL = "sync"
        private const val NOTIF_ID = 1
    }
}

/**
 * Счётчики копирования: сколько файлов и байт, сглаженная скорость.
 * Раз в секунду отдаёт прогресс экрану и обновляет уведомление.
 */
class CopyProgress(
    private val worker: ListenableWorker,
    private val notifier: CopyNotifier,
    val total: Int,
    val totalBytes: Long,
) {
    var index = 0
        private set
    var errors = 0
    var bytesDone = 0L
    var completed = 0
        private set
    private var currentName = ""
    private var lastTick = SystemClock.elapsedRealtime()
    private var lastBytes = 0L
    private var speed = 0.0

    @Synchronized
    fun startFile(i: Int, name: String) {
        index = maxOf(index, i)
        currentName = name
        publish()
    }

    /** Файл не скопировался: двигаем общий прогресс, чтобы он не «застревал». */
    private val startedAt = SystemClock.elapsedRealtime()

    /** Пишет в журнал среднюю скорость — чтобы было с чем сравнивать. */
    fun logAverage(ctx: android.content.Context) {
        val sec = (SystemClock.elapsedRealtime() - startedAt) / 1000.0
        if (sec >= 1 && bytesDone > 0) AppLog.add(ctx, str(R.string.log_avg_speed, formatBytes((bytesDone / sec).toLong())))
    }

    @Synchronized
    fun fileCopied() {
        completed++
    }

    @Synchronized
    fun skipFile(sentForFile: Long, size: Long) {
        errors++
        bytesDone += (size - sentForFile).coerceAtLeast(0)
    }

    @Synchronized
    fun onBytes(n: Int) {
        // Нажали «Стоп»: обрываем текущий файл сразу, не дожидаясь его конца.
        if (worker.isStopped) throw CopyStoppedException()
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

    @Synchronized
    fun publish() {
        worker.setProgressAsync(
            workDataOf(
                CopyKeys.DONE to index, CopyKeys.COPIED to completed, CopyKeys.TOTAL to total, CopyKeys.FILE to currentName,
                CopyKeys.ERRORS to errors, CopyKeys.BYTES to bytesDone,
                CopyKeys.TOTAL_BYTES to totalBytes, CopyKeys.SPEED to speed.toLong(),
            )
        )
        val pct = if (totalBytes > 0) (bytesDone * 1000 / totalBytes).toInt() else 0
        val speedText = if (speed > 0) " · " + str(R.string.speed_per_sec, formatBytes(speed.toLong())) else ""
        notifier.show(
            str(R.string.notif_copy_progress, index + 1, total, currentName, formatBytes(bytesDone), formatBytes(totalBytes)) + speedText,
            pct, 1000,
        )
    }
}

/** Поток, который сообщает, сколько байт прочитано: для подсчёта скорости. */
class CountingStream(input: InputStream, private val onBytes: (Int) -> Unit) : FilterInputStream(input) {
    override fun read(): Int = super.read().also { if (it >= 0) onBytes(1) }
    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also { if (it > 0) onBytes(it) }
}

/** Итог копирования одной строкой: «Скопировано с NAS: 40 из 42, ошибок: 2». */
fun copySummary(from: String, copied: Int, total: Int, errors: Int): String =
    str(R.string.copy_summary, from, copied, total) + if (errors > 0) str(R.string.copy_summary_errors, errors) else ""
