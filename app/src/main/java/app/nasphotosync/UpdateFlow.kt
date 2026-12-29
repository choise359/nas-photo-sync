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

    // Найденная версия хранится на диске: когда пользователь разрешает установку,
    // Android перезапускает программу, и обновление должно продолжиться с того же места.
    private fun p(ctx: Context) = ctx.getSharedPreferences("update", Context.MODE_PRIVATE)
    private fun file(ctx: Context) = ApkInstaller.file(ctx.applicationContext)

    /** Восстановить после перезапуска и, если разрешение уже дали, открыть установку. */
    fun resume(ctx: Context) {
        val p = p(ctx)
        if (state.value is State.None) {
            val code = p.getLong("code", 0)
            if (code <= Updater.currentVersionCode(ctx)) return
            val u = Updater.Update(code, p.getString("name", "") ?: "", p.getString("url", "") ?: "")
            state.value = if (p.getBoolean("ready", false) && file(ctx).exists()) State.Ready(u, file(ctx)) else State.Available(u)
        }
        val s = state.value
        if (p.getBoolean("waiting", false) && s is State.Ready && ctx.packageManager.canRequestPackageInstalls()) {
            install(ctx, s.file)
        }
    }

    /** Нашли новую версию. Идущую загрузку не сбиваем. */
    fun found(ctx: Context, u: Updater.Update) {
        when (val s = state.value) {
            is State.Downloading -> return
            is State.Ready -> if (s.u.versionCode == u.versionCode && s.file.exists()) return
            else -> {}
        }
        p(ctx).edit().putLong("code", u.versionCode).putString("name", u.versionName).putString("url", u.url)
            .putBoolean("ready", false).putBoolean("waiting", false).apply()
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
        p(app).edit().putBoolean("ready", false).apply()
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching { ApkInstaller.download(app, u.url) { p -> state.postValue(State.Downloading(u, p)) } }
            }
            res.onSuccess { f ->
                p(app).edit().putBoolean("ready", true).apply()
                state.value = State.Ready(u, f)
                install(ctx, f)
            }.onFailure { state.value = State.Failed(u, it.message ?: it.javaClass.simpleName) }
        }
    }

    private fun install(ctx: Context, f: File) {
        runCatching {
            // Запоминаем до открытия настроек: после разрешения программу перезапустят
            p(ctx).edit().putBoolean("waiting", !ctx.packageManager.canRequestPackageInstalls()).commit()
            if (!ApkInstaller.install(ctx, f)) Toast.makeText(ctx, str(R.string.update_allow), Toast.LENGTH_LONG).show()
        }.onFailure { Toast.makeText(ctx, str(R.string.tv_update_failed, it.message ?: ""), Toast.LENGTH_LONG).show() }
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
