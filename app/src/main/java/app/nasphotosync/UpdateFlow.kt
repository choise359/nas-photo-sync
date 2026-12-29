package app.nasphotosync

import android.content.Context
import android.widget.Toast
import androidx.lifecycle.MutableLiveData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Обновление на телефоне: скачать с процентами и открыть системную установку. Общее для всех экранов. */
object UpdateFlow {
    sealed class State {
        object None : State()
        data class Available(val u: Updater.Update) : State()
        data class Downloading(val u: Updater.Update, val percent: Int) : State()
        data class Ready(val u: Updater.Update, val file: File) : State()
        data class Failed(val u: Updater.Update, val message: String) : State()
    }

    val state = MutableLiveData<State>(State.None)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Ждём, пока пользователь разрешит установку в настройках Android. */
    private var waitingPermission = false

    /** Нашли новую версию. Идущую загрузку не сбиваем. */
    fun found(u: Updater.Update) {
        when (val s = state.value) {
            is State.Downloading -> return
            is State.Ready -> if (s.u.versionCode == u.versionCode && s.file.exists()) return
            else -> {}
        }
        state.value = State.Available(u)
    }

    /** Нажали на строку обновления. */
    fun tap(ctx: Context) {
        when (val s = state.value) {
            is State.Available -> download(ctx, s.u)
            is State.Failed -> download(ctx, s.u)
            is State.Ready -> if (s.file.exists()) install(ctx, s.file) else download(ctx, s.u)
            else -> {}
        }
    }

    private fun download(ctx: Context, u: Updater.Update) {
        val app = ctx.applicationContext
        state.value = State.Downloading(u, 0)
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { ApkInstaller.download(app, u.url) { p -> state.postValue(State.Downloading(u, p)) } }
            }
            res.onSuccess { f ->
                state.value = State.Ready(u, f)
                install(ctx, f)
            }.onFailure { state.value = State.Failed(u, it.message ?: it.javaClass.simpleName) }
        }
    }

    private fun install(ctx: Context, f: File) {
        runCatching {
            waitingPermission = !ApkInstaller.install(ctx, f)
            if (waitingPermission) Toast.makeText(ctx, str(R.string.update_allow), Toast.LENGTH_LONG).show()
        }.onFailure { Toast.makeText(ctx, str(R.string.tv_update_failed, it.message ?: ""), Toast.LENGTH_LONG).show() }
    }

    /** Вернулись из настроек с разрешением — продолжаем установку сами. */
    fun onResume(ctx: Context) {
        val s = state.value
        if (waitingPermission && s is State.Ready && ctx.packageManager.canRequestPackageInstalls()) {
            waitingPermission = false
            install(ctx, s.file)
        }
    }

    /** Подпись строки обновления; null — показывать нечего. */
    fun text(s: State?): String? = when (s) {
        is State.Available -> str(R.string.update_banner, s.u.versionName)
        is State.Downloading -> str(R.string.tv_update_downloading, s.percent)
        is State.Ready -> str(R.string.update_install, s.u.versionName)
        is State.Failed -> str(R.string.tv_update_failed, s.message)
        else -> null
    }
}
