package app.nasphotosync

import android.app.Application
import android.content.Context

/** Доступ к ресурсам (переведённым строкам) из любого места кода. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        ctx = applicationContext
    }

    companion object {
        lateinit var ctx: Context
            private set
    }
}

/** Строка на языке системы. */
fun str(id: Int, vararg args: Any): String = App.ctx.getString(id, *args)

/** Строка с числом и правильным окончанием: 1 файл / 2 файла / 5 файлов. */
fun qty(id: Int, n: Int, vararg args: Any): String =
    App.ctx.resources.getQuantityString(id, n, *(arrayOf<Any>(n) + args))
