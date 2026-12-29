package app.nasphotosync

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale

/** Язык приложения: как в системе или выбранный в настройках. */
object Lang {
    /** Код языка → его название на нём самом. */
    val all = listOf(
        "ru" to "Русский",
        "en" to "English",
        "es" to "Español",
        "fr" to "Français",
        "it" to "Italiano",
        "zh" to "中文",
    )

    /** Пустая строка — язык системы. */
    fun code(ctx: Context): String =
        ctx.getSharedPreferences("lang", Context.MODE_PRIVATE).getString("code", "") ?: ""

    /** Версия 1.4.4 хранила язык иначе (и на Android 13+ ещё и в системе): переносим выбор один раз. */
    fun migrate(app: Context) {
        val p = app.getSharedPreferences("lang", Context.MODE_PRIVATE)
        if (p.contains("code")) return
        val old = app.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("lang", "") ?: ""
        p.edit().putString("code", old).commit()
        if (android.os.Build.VERSION.SDK_INT >= 33) runCatching {
            app.getSystemService(android.app.LocaleManager::class.java).applicationLocales = android.os.LocaleList.getEmptyLocaleList()
        }
    }

    fun wrap(base: Context): Context {
        val code = code(base)
        val locale = if (code.isEmpty()) systemLocale() else Locale.forLanguageTag(code)
        Locale.setDefault(locale) // даты и числа
        if (code.isEmpty()) return base
        val conf = Configuration(base.resources.configuration)
        conf.setLocale(locale)
        return base.createConfigurationContext(conf)
    }

    private fun systemLocale(): Locale = Resources.getSystem().configuration.locales[0]

    fun label(ctx: Context): String =
        all.firstOrNull { it.first == code(ctx) }?.second ?: ctx.getString(R.string.language_system)

    /** Список языков; после выбора экран открывается заново уже на новом языке. */
    fun choose(a: AppCompatActivity) {
        val codes = listOf("") + all.map { it.first }
        val names = (listOf(a.getString(R.string.language_system)) + all.map { it.second }).toTypedArray()
        AlertDialog.Builder(a)
            .setTitle(R.string.language)
            .setSingleChoiceItems(names, codes.indexOf(code(a)).coerceAtLeast(0)) { d, i ->
                d.dismiss()
                if (codes[i] != code(a)) {
                    a.getSharedPreferences("lang", Context.MODE_PRIVATE).edit().putString("code", codes[i]).commit()
                    App.updateLanguage()
                    a.recreate()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}

/** Экран на выбранном языке. Если язык сменили на другом экране, пересоздаётся при возврате. */
abstract class BaseActivity : AppCompatActivity() {
    private var shownLang = ""

    override fun attachBaseContext(newBase: Context) {
        shownLang = Lang.code(newBase)
        super.attachBaseContext(Lang.wrap(newBase))
    }

    override fun onResume() {
        super.onResume()
        if (shownLang != Lang.code(this)) window.decorView.post { recreate() }
    }
}
