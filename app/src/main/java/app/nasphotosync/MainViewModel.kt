package app.nasphotosync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Что показывает главный экран получателя. */
sealed class ScreenState {
    object Idle : ScreenState()
    object Scanning : ScreenState()
    data class Found(val kind: String, val result: ScanResult, val free: Long, val address: String?) : ScreenState()
    data class Failed(val kind: String, val message: String) : ScreenState()
    data class Copied(val kind: String, val copied: Int, val total: Int, val errors: Int, val note: String?) : ScreenState()
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    val state = MutableLiveData<ScreenState>(ScreenState.Idle)

    /** Видели ли мы копирование запущенным в этой сессии (чтобы не показывать старый итог). */
    var sawCopyRunning = false

    private var job: Job? = null

    fun scan(kind: String) {
        if (state.value is ScreenState.Scanning) return
        state.value = ScreenState.Scanning
        job = viewModelScope.launch {
            val ctx = getApplication<Application>()
            val next = withContext(Dispatchers.IO) {
                try {
                    val (src, startDate) = Sources.open(ctx, kind)
                    SyncDb(ctx).use { db ->
                        src.use {
                            val r = Scanner.scan(src, kind, startDate, db) { !isActive }
                            val address = if (kind == Prefs.SRC_PHONE) Prefs.phone(ctx).address else null
                            ScreenState.Found(kind, r, Storage.freeBytes(), address)
                        }
                    }
                } catch (e: Exception) {
                    ScreenState.Failed(kind, friendlyError(e))
                }
            }
            state.value = next
        }
    }

    fun reset() {
        job?.cancel()
        state.value = ScreenState.Idle
    }

    private fun friendlyError(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            msg.startsWith("не заполнено") -> "Не заполнено: ${msg.substringAfter(": ")}. Открой настройки."
            msg.contains("STATUS_LOGON_FAILURE") -> "Неверный логин или пароль NAS."
            msg.contains("STATUS_BAD_NETWORK_NAME") -> "На NAS нет такой общей папки. Проверь путь до папки."
            msg.contains("STATUS_OBJECT_NAME_NOT_FOUND") || msg.contains("STATUS_OBJECT_PATH_NOT_FOUND") ->
                "Папка не найдена на NAS. Проверь путь."
            else -> msg + (e.cause?.message?.let { "\n($it)" } ?: "")
        }
    }
}
