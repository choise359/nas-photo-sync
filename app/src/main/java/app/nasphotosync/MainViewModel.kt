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
    data class Scanning(val dirs: Int = 0, val files: Int = 0) : ScreenState()
    data class Found(val kind: String, val result: ScanResult, val free: Long, val address: String?, val skippedDirs: Int = 0) : ScreenState()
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
        state.value = ScreenState.Scanning()
        job = viewModelScope.launch {
            val ctx = getApplication<Application>()
            val next = withContext(Dispatchers.IO) {
                try {
                    val (src, startDate) = Sources.open(ctx, kind)
                    // Пока идёт обход, раз в полсекунды показываем, сколько уже просмотрено.
                    val ticker = launch(kotlinx.coroutines.Dispatchers.Main) {
                        while (isActive) {
                            state.value = ScreenState.Scanning(src.progress.dirs.get(), src.progress.files.get())
                            kotlinx.coroutines.delay(500)
                        }
                    }
                    try { SyncDb(ctx).use { db ->
                        src.use {
                            val r = Scanner.scan(src, kind, startDate, db) { !isActive }
                            val address = if (kind == Prefs.SRC_PHONE) Prefs.phone(ctx).address else null
                            ScreenState.Found(kind, r, Storage.freeBytes(), address, src.progress.skipped.get())
                        }
                    } } finally { ticker.cancel() }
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
            e is NotFilledException -> str(R.string.err_open_settings, e.field)
            msg.contains("STATUS_LOGON_FAILURE") -> str(R.string.err_nas_logon)
            msg.contains("STATUS_BAD_NETWORK_NAME") -> str(R.string.err_nas_no_share)
            msg.contains("STATUS_OBJECT_NAME_NOT_FOUND") || msg.contains("STATUS_OBJECT_PATH_NOT_FOUND") ->
                str(R.string.err_nas_no_folder)
            else -> msg + (e.cause?.message?.let { "\n($it)" } ?: "")
        }
    }
}
