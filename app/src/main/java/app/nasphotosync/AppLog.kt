package app.nasphotosync

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Простой журнал в файле приложения, последние записи показываются на экране. */
object AppLog {
    private const val MAX_LINES = 500
    private val fmt = SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault())

    private fun file(ctx: Context) = File(ctx.filesDir, "log.txt")

    @Synchronized
    fun add(ctx: Context, msg: String) {
        val f = file(ctx)
        f.appendText("${fmt.format(Date())}  $msg\n")
        val lines = f.readLines()
        if (lines.size > MAX_LINES * 2) f.writeText(lines.takeLast(MAX_LINES).joinToString("\n", postfix = "\n"))
    }

    @Synchronized
    fun read(ctx: Context, last: Int = 100): String {
        val f = file(ctx)
        if (!f.exists()) return ""
        return f.readLines().takeLast(last).reversed().joinToString("\n")
    }

    @Synchronized
    fun clear(ctx: Context) {
        file(ctx).delete()
    }
}
