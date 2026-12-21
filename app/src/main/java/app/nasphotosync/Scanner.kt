package app.nasphotosync

import android.os.Environment
import android.os.StatFs
import java.util.Locale

data class ScanResult(
    val newFiles: List<RemoteFile>,
    val totalOnNas: Int,
    val alreadyCopied: Int,
    val beforeStartDate: Int,
    val stillUploading: Int,
) {
    val newBytes: Long get() = newFiles.sumOf { it.size }
}

object Scanner {
    /** Файлы, изменённые недавно, возможно ещё загружаются на NAS: их берём в следующий раз. */
    private const val UPLOAD_GRACE_MS = 2 * 60 * 1000L

    fun scan(src: SmbSource, cfg: Config, db: SyncDb, isCancelled: () -> Boolean): ScanResult {
        val copied = db.copiedPaths()
        val now = System.currentTimeMillis()
        val result = ArrayList<RemoteFile>()
        var total = 0; var already = 0; var before = 0; var uploading = 0

        src.walk(cfg.smbPath, isCancelled) { f ->
            total++
            when {
                f.path in copied -> already++
                f.arrived < cfg.startDate -> before++
                now - f.modified < UPLOAD_GRACE_MS -> uploading++
                else -> result.add(f)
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
