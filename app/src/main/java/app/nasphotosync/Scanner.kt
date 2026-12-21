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
}

object Scanner {
    /** Файлы, изменённые недавно, возможно ещё загружаются: их берём в следующий раз. */
    private const val UPLOAD_GRACE_MS = 2 * 60 * 1000L

    fun scan(src: MediaSource, startDate: Long, db: SyncDb, isCancelled: () -> Boolean): ScanResult {
        val copiedKeys = db.copiedKeys()
        val copiedNameSizes = db.copiedNameSizes()
        val now = System.currentTimeMillis()
        val result = ArrayList<RemoteFile>()
        val seen = HashSet<String>()
        var total = 0; var already = 0; var before = 0; var uploading = 0

        src.walk(isCancelled) { f ->
            total++
            val ns = SyncDb.nameSizeKey(f.name, f.size)
            when {
                f.key in copiedKeys || ns in copiedNameSizes || ns in seen -> already++
                f.arrived < startDate -> before++
                now - f.modified < UPLOAD_GRACE_MS -> uploading++
                else -> { result.add(f); seen.add(ns) }
            }
        }
        // Копируем от старых к новым: в «Камере» порядок будет естественным.
        result.sortBy { it.arrived }
        return ScanResult(result, total, already, before, uploading)
    }
}

object Storage {
    fun freeBytes(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
}

fun formatBytes(b: Long): String = when {
    b >= 1L shl 30 -> String.format(Locale.US, "%.1f ГБ", b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> String.format(Locale.US, "%.1f МБ", b / (1L shl 20).toDouble())
    else -> String.format(Locale.US, "%d КБ", b / 1024)
}

fun formatDuration(seconds: Long): String = when {
    seconds >= 3600 -> "${seconds / 3600} ч ${(seconds % 3600) / 60} мин"
    seconds >= 60 -> "${seconds / 60} мин"
    else -> "$seconds с"
}
