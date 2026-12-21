package app.nasphotosync

import android.content.Context
import androidx.appcompat.app.AlertDialog

/**
 * Поддержать проект. Ссылки заполняются, когда автор заведёт страницы.
 * В сборке для Google Play раздела нет: правила Play запрещают ссылки на внешние платежи.
 */
object Donations {
    /** Подпись (ресурс) → ссылка. Пустые ссылки не показываются. */
    private val links = listOf(
        R.string.donate_boosty to "",   // Boosty: карты РФ
        R.string.donate_intl to "",     // зарубежные карты (Visa/Mastercard)
        R.string.donate_crypto to "",   // криптовалюта (USDT)
    )

    val available: Boolean get() = BuildConfig.DONATIONS && links.any { it.second.isNotBlank() }

    fun show(ctx: Context) {
        val items = links.filter { it.second.isNotBlank() }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.donate_title)
            .setMessage(R.string.donate_text)
            .setItems(items.map { ctx.getString(it.first) }.toTypedArray()) { _, i -> openUrl(ctx, items[i].second) }
            .setNegativeButton(R.string.close, null)
            .show()
    }
}
