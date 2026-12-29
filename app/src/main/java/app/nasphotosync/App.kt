package app.nasphotosync

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import java.util.Locale

/** Доступ к ресурсам (переведённым строкам) из любого места кода. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        base = applicationContext
        applyLanguage(language(this))
    }

    companion object {
        private lateinit var base: Context
        @Volatile private var localized: Context? = null

        /** Контекст с языком, выбранным в настройках (или системным). */
        val ctx: Context get() = localized ?: base

        /** Выбранный язык: "" — как в системе, "ru", "en". */
        fun language(c: Context): String =
            c.getSharedPreferences("ui", Context.MODE_PRIVATE).getString("lang", "") ?: ""

        fun setLanguage(c: Context, tag: String) {
            c.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putString("lang", tag).apply()
            applyLanguage(tag)
        }

        /** Язык для экранов (AppCompat пересоздаёт их) и для текстов служб и уведомлений. */
        private fun applyLanguage(tag: String) {
            localized = if (tag.isEmpty()) null else base.createConfigurationContext(
                Configuration(base.resources.configuration).apply { setLocale(Locale.forLanguageTag(tag)) }
            )
            AppCompatDelegate.setApplicationLocales(
                if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList() else LocaleListCompat.forLanguageTags(tag)
            )
        }

        /** Названия вариантов для выбора: как в системе, русский, English. */
        val languageTags = listOf("", "ru", "en")
        fun languageLabel(tag: String): String = when (tag) {
            "ru" -> str(R.string.lang_ru)
            "en" -> str(R.string.lang_en)
            else -> str(R.string.lang_system)
        }
    }
}

/** Строка на выбранном языке. */
fun str(id: Int, vararg args: Any): String = App.ctx.getString(id, *args)

/** Строка с числом и правильным окончанием: 1 файл / 2 файла / 5 файлов. */
fun qty(id: Int, n: Int): String = App.ctx.resources.getQuantityString(id, n, n)

/** Окно выбора языка. После выбора экраны пересоздаются на новом языке. */
fun showLanguageDialog(a: android.app.Activity, onChanged: () -> Unit = {}) {
    val tags = App.languageTags
    val cur = tags.indexOf(App.language(a)).coerceAtLeast(0)
    androidx.appcompat.app.AlertDialog.Builder(a)
        .setTitle(R.string.language)
        .setSingleChoiceItems(tags.map { App.languageLabel(it) }.toTypedArray(), cur) { d, which ->
            d.dismiss()
            if (which != cur) { App.setLanguage(a, tags[which]); onChanged() }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
}
