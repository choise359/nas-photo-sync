package app.nasphotosync

import android.os.Environment
import android.os.StatFs
import java.util.Locale

data class ScanResult(
    val newFiles: List<RemoteFile>,
    val totalInSource: Int,
    val alreadyCopied: Int,
    val beforeStartDate: Int,
    val stillUploading: Int,
) {
    val newBytes: Long get() = newFiles.sumOf { it.size }

    /**
     * Сколько файлов и байт поместится на телефон, если оставить [Storage.RESERVE] свободным.
     * Считается в том же порядке, в каком идёт копирование (от старых к новым).
     */
    fun fitting(free: Long): Pair<Int, Long> {
        var bytes = 0L
        var count = 0
        for (f in newFiles) {
            if (bytes + f.size > free - Storage.RESERVE) break
            bytes += f.size
            count++
        }
        return count to bytes
    }
}

object Scanner {
    /** Файлы, изменённые недавно, возможно ещё загружаются: их берём в следующий раз. */
    private const val UPLOAD_GRACE_MS = 2 * 60 * 1000L

    fun scan(src: MediaSource, kind: String, startDate: Long, db: SyncDb, isCancelled: () -> Boolean): ScanResult =
        if (kind == Prefs.SRC_PHONE) scanPhone(src, db, isCancelled) else scanNas(src, startDate, db, isCancelled)

    /** NAS: уже скопированные по пути, фильтр по дате, пропуск ещё загружающихся. */
    private fun scanNas(src: MediaSource, startDate: Long, db: SyncDb, isCancelled: () -> Boolean): ScanResult {
        val copiedKeys = db.copiedKeys()
        val now = System.currentTimeMillis()
        val result = ArrayList<RemoteFile>()
        var total = 0; var already = 0; var before = 0; var uploading = 0

        src.walk(isCancelled) { f ->
            total++
            when {
                f.key in copiedKeys -> already++
                f.arrived < startDate -> before++
                now - f.modified < UPLOAD_GRACE_MS -> uploading++
                else -> result.add(f)
            }
        }
        result.sortBy { it.arrived }
        return ScanResult(result, total, already, before, uploading)
    }

    /** Телефон: без даты. Уже скопированные — по ключу или по имени и размеру среди копий с телефона. */
    private fun scanPhone(src: MediaSource, db: SyncDb, isCancelled: () -> Boolean): ScanResult {
        val copiedKeys = db.copiedKeys()
        val copiedNameSizes = db.copiedPhoneNameSizes()
        val result = ArrayList<RemoteFile>()
        var total = 0; var already = 0

        src.walk(isCancelled) { f ->
            total++
            val ns = SyncDb.nameSizeKey(f.name, f.size)
            if (f.key in copiedKeys || ns in copiedNameSizes) already++ else result.add(f)
        }
        // Копируем от старых к новым: в «Камере» порядок будет естественным.
        result.sortBy { it.arrived }
        return ScanResult(result, total, already, 0, 0)
    }
}

object Storage {
    /** Сколько места всегда оставляем свободным на телефоне. */
    const val RESERVE = 1L shl 30

    fun freeBytes(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
}

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> str(R.string.unit_gb, b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> str(R.string.unit_mb, b / (1L shl 20).toDouble())
    else -> str(R.string.unit_kb, b / 1024)
}

/** Скорость в мегабитах в секунду (как у провайдеров и роутеров). */
fun formatSpeed(bytesPerSec: Long): String {
    val mbit = bytesPerSec * 8 / 1_000_000.0
    return if (mbit >= 100) str(R.string.unit_mbit_s_int, mbit.toInt()) else str(R.string.unit_mbit_s, mbit)
}

fun formatDuration(seconds: Long): String = when {
    seconds >= 3600 -> str(R.string.dur_h, seconds / 3600, (seconds % 3600) / 60)
    seconds >= 60 -> str(R.string.dur_m, seconds / 60)
    else -> str(R.string.dur_s, seconds)
}
