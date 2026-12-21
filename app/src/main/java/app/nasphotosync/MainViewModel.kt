package app.nasphotosync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Предпросмотр: подключиться, найти новые файлы и показать, сколько их и сколько весят. */
class MainViewModel(app: Application) : AndroidViewModel(app) {

    val scanText = MutableLiveData("")
    val scanning = MutableLiveData(false)
    /** Есть что копировать по результатам последнего поиска. */
    val readyToCopy = MutableLiveData(false)

    fun scan(cfg: Config) {
        if (scanning.value == true) return
        scanning.value = true
        readyToCopy.value = false
        scanText.value = "Подключение к ${cfg.host}…"

        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val (text, ready) = withContext(Dispatchers.IO) {
                try {
                    SyncDb(ctx).use { db ->
                        SmbSource(cfg).use { src ->
                            val r = Scanner.scan(src, cfg, db) { !isActive }
                            val free = Storage.freeBytes()
                            val t = buildString {
                                appendLine("Фото и видео на NAS: ${r.totalOnNas}")
                                appendLine("Уже скопированы раньше: ${r.alreadyCopied}")
                                appendLine("Появились до выбранной даты: ${r.beforeStartDate}")
                                if (r.stillUploading > 0) appendLine("Ещё загружаются, возьмём позже: ${r.stillUploading}")
                                appendLine()
                                appendLine("НОВЫХ К КОПИРОВАНИЮ: ${r.newFiles.size} (${formatBytes(r.newBytes)})")
                                append("Свободно на телефоне: ${formatBytes(free)}")
                                if (r.newBytes > free - (1L shl 30)) {
                                    append("\n\n⚠ Места не хватит на все файлы. Копирование остановится, когда останется 1 ГБ.")
                                }
                            }
                            t to r.newFiles.isNotEmpty()
                        }
                    }
                } catch (e: Exception) {
                    ("Не удалось подключиться:\n${e.message ?: e.javaClass.simpleName}" +
                        (e.cause?.message?.let { "\n($it)" } ?: "")) to false
                }
            }
            scanText.value = text
            readyToCopy.value = ready
            scanning.value = false
        }
    }

    fun invalidateScan() {
        readyToCopy.value = false
    }
}
