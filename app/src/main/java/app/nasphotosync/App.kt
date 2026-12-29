package app.nasphotosync

import android.app.Application
import android.content.Context
import android.content.res.Configuration

/** Доступ к ресурсам (переведённым строкам) из любого места кода. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        self = this
        Lang.migrate(this)
        updateLanguage()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLanguage()
    }

    companion object {
        private lateinit var self: App

        /** Контекст на языке, выбранном в настройках (для служб, уведомлений и журнала). */
        @Volatile
        lateinit var ctx: Context
            private set

        fun updateLanguage() { ctx = Lang.wrap(self) }
    }
}

/** Строка на языке приложения. */
fun str(id: Int, vararg args: Any): String = App.ctx.getString(id, *args)

/** Строка с числом и правильным окончанием: 1 файл / 2 файла / 5 файлов. */
fun qty(id: Int, n: Int): String = App.ctx.resources.getQuantityString(id, n, n)
