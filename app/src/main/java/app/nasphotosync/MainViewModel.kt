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
    /** Результат поиска телефона-источника в сети. */
    val findText = MutableLiveData("")
    val addressFound = MutableLiveData<String?>(null)

    fun scan(kind: String) {
        if (scanning.value == true) return
        scanning.value = true
        readyToCopy.value = false
        scanText.value = "Подключение ${Sources.to(kind)}…"

        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val (text, ready) = withContext(Dispatchers.IO) {
                try {
                    val (src, startDate) = Sources.open(ctx, kind)
                    SyncDb(ctx).use { db ->
                        src.use {
                            val r = Scanner.scan(src, kind, startDate, db) { !isActive }
                            val free = Storage.freeBytes()
                            val t = buildString {
                                if (kind == Prefs.SRC_PHONE) {
                                    appendLine("Фото и видео в источнике: ${r.totalInSource}")
                                    appendLine("Скопировано ранее с телефона: ${r.alreadyCopied}")
                                } else {
                                    appendLine("Фото и видео на NAS: ${r.totalInSource}")
                                    appendLine("Уже скопированы раньше: ${r.alreadyCopied}")
                                    appendLine("Появились до выбранной даты: ${r.beforeStartDate}")
                                    if (r.stillUploading > 0) appendLine("Ещё загружаются, возьмём позже: ${r.stillUploading}")
                                }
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
                    ("Не удалось подключиться ${Sources.to(kind)}:\n${e.message ?: e.javaClass.simpleName}" +
                        (e.cause?.message?.let { "\n($it)" } ?: "")) to false
                }
            }
            if (kind == Prefs.SRC_PHONE) addressFound.value = Prefs.phone(ctx).address
            scanText.value = text
            readyToCopy.value = ready
            scanning.value = false
        }
    }

    fun findPhone() {
        findText.value = "Ищу телефон-источник в сети…"
        viewModelScope.launch {
            val ctx = getApplication<Application>()
            val found = Discovery.find(ctx)
            if (found != null) {
                Prefs.savePhoneAddress(ctx, found)
                addressFound.value = found
                findText.value = "Найден: $found"
            } else {
                findText.value = "Не найден. Включи раздачу на телефоне-источнике и проверь, что телефоны в одной Wi‑Fi сети."
            }
        }
    }

    fun invalidateScan() {
        readyToCopy.value = false
    }
}
