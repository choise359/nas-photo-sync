package app.nasphotosync

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import kotlin.math.min

fun Context.dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun Context.color(id: Int): Int = ContextCompat.getColor(this, id)

/** Русские окончания: 1 файл, 2 файла, 5 файлов. */
fun plural(n: Int, one: String, few: String, many: String): String {
    val m10 = n % 10
    val m100 = n % 100
    return when {
        m10 == 1 && m100 != 11 -> one
        m10 in 2..4 && m100 !in 12..14 -> few
        else -> many
    }
}

fun filesWord(n: Int) = plural(n, "файл", "файла", "файлов")

/** Число с пробелами по тысячам: 12 480. */
fun formatCount(n: Int): String = String.format("%,d", n).replace(',', ' ')

/** Строка «подпись … значение» в карточке сводки. */
fun LinearLayout.addRow(label: String, value: String) {
    val ctx = context
    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, ctx.dp(5), 0, ctx.dp(5))
    }
    row.addView(TextView(ctx).apply {
        text = label
        textSize = 14f
        setTextColor(ctx.color(R.color.muted))
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(TextView(ctx).apply {
        text = value
        textSize = 14f
        gravity = Gravity.END
        setTextColor(ctx.color(R.color.ink))
        setTypeface(typeface, Typeface.BOLD)
    })
    addView(row)
}

/** Две строки: основная и серая подпись под ней. */
fun twoLine(ctx: Context, title: String, subtitle: String): CharSequence {
    val sb = SpannableStringBuilder(title)
    sb.setSpan(StyleSpan(Typeface.BOLD), 0, title.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.append("\n")
    val start = sb.length
    sb.append(subtitle)
    sb.setSpan(ForegroundColorSpan(ctx.color(R.color.muted)), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.setSpan(AbsoluteSizeSpan(13, true), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    return sb
}

/** Открывает в файловом менеджере папку, куда копировали файлы с NAS. */
fun openFilesFolder(ctx: Context) {
    val tree = Prefs.filesTree(ctx)?.let { android.net.Uri.parse(it) }
    if (tree == null) {
        android.widget.Toast.makeText(ctx, "Папка ещё не выбрана", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val docId = runCatching { android.provider.DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
    val dir = docId?.let { android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, it) } ?: tree
    val intents = listOf(
        android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(dir, android.provider.DocumentsContract.Document.MIME_TYPE_DIR),
        android.content.Intent(android.content.Intent.ACTION_VIEW)
            .setDataAndType(dir, "resource/folder"),
    )
    for (i in intents) {
        i.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { ctx.startActivity(i); true }.getOrDefault(false)) return
    }
    val path = docId?.substringAfter(':')?.ifEmpty { "корень памяти" } ?: ""
    android.widget.Toast.makeText(ctx, "Не нашлось приложения, чтобы открыть папку. Она тут: $path", android.widget.Toast.LENGTH_LONG).show()
}

fun showLogDialog(ctx: Context) {
    val tv = TextView(ctx).apply {
        text = AppLog.read(ctx, 300).ifEmpty { "Журнал пуст" }
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
    }
    val scroll = android.widget.ScrollView(ctx).apply { addView(tv) }
    AlertDialog.Builder(ctx)
        .setTitle("Журнал")
        .setView(scroll)
        .setPositiveButton("Закрыть", null)
        .setNeutralButton("Очистить") { _, _ -> AppLog.clear(ctx) }
        .show()
}

/** Кольцо прогресса копирования. */
class RingView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    var progress: Float = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidate() }

    private val stroke = ctx.dp(14).toFloat()
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = stroke; color = ctx.color(R.color.track)
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND
        color = ctx.color(R.color.accent)
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        val size = min(width, height).toFloat()
        val l = (width - size) / 2 + stroke / 2
        val t = (height - size) / 2 + stroke / 2
        rect.set(l, t, l + size - stroke, t + size - stroke)
        canvas.drawArc(rect, 0f, 360f, false, track)
        if (progress > 0f) canvas.drawArc(rect, -90f, 360f * progress, false, arc)
    }
}
