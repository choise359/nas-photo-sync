package app.nasphotosync

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.provider.DocumentsContract
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile
import kotlin.math.min

fun Context.dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

fun Context.color(id: Int): Int = ContextCompat.getColor(this, id)

/**
 * С Android 15 приложение рисуется под строкой состояния и панелью навигации.
 * Добавляем к отступам корневого view их высоту, чтобы ничего не залезало под них.
 */
fun View.applySystemBarsPadding() {
    val start = paddingStart; val top = paddingTop; val end = paddingEnd; val bottom = paddingBottom
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
        v.setPaddingRelative(start + bars.left, top + bars.top, end + bars.right, bottom + maxOf(bars.bottom, ime.bottom))
        insets
    }
}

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

/** Понятное имя папки, выбранной через системный диалог: «Download/NAS». */
fun folderLabel(ctx: Context, tree: Uri): String {
    val id = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
    return id?.substringAfter(':')?.ifEmpty { ctx.getString(R.string.phone_storage) }
        ?: DocumentFile.fromTreeUri(ctx, tree)?.name
        ?: tree.toString()
}

/** Открывает в файловом менеджере папку, куда копировали файлы с NAS. */
fun openFilesFolder(ctx: Context) {
    val tree = Prefs.filesTree(ctx)?.let { Uri.parse(it) }
        ?: return Toast.makeText(ctx, R.string.toast_no_folder_yet, Toast.LENGTH_SHORT).show()
    val docId = runCatching { DocumentsContract.getTreeDocumentId(tree) }.getOrNull()
    val dir = docId?.let { DocumentsContract.buildDocumentUriUsingTree(tree, it) } ?: tree
    for (type in listOf(DocumentsContract.Document.MIME_TYPE_DIR, "resource/folder")) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(dir, type)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            ctx.startActivity(i)
            return
        } catch (_: ActivityNotFoundException) {
        }
    }
    Toast.makeText(ctx, ctx.getString(R.string.toast_folder_here, folderLabel(ctx, tree)), Toast.LENGTH_LONG).show()
}

/** Открывает ссылку в браузере. */
fun openUrl(ctx: Context, url: String) {
    try {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(ctx, url, Toast.LENGTH_LONG).show()
    }
}

fun showLogDialog(ctx: Context) {
    val tv = TextView(ctx).apply {
        text = AppLog.read(ctx, 300).ifEmpty { ctx.getString(R.string.log_empty) }
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(ctx.dp(20), ctx.dp(8), ctx.dp(20), ctx.dp(8))
    }
    AlertDialog.Builder(ctx)
        .setTitle(R.string.log)
        .setView(ScrollView(ctx).apply { addView(tv) })
        .setPositiveButton(R.string.close, null)
        .setNeutralButton(R.string.clear) { _, _ -> AppLog.clear(ctx) }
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

/** Открывает Google Фото и подсказывает, где там «Освободить место». */
fun openGooglePhotos(a: android.app.Activity) {
    val intent = a.packageManager.getLaunchIntentForPackage("com.google.android.apps.photos")
    if (intent == null) {
        android.widget.Toast.makeText(a, R.string.toast_no_google_photos, android.widget.Toast.LENGTH_LONG).show()
        return
    }
    // Прямой ссылки на этот раздел Google не даёт: открываем приложение и подсказываем путь.
    android.widget.Toast.makeText(a, R.string.toast_free_space_hint, android.widget.Toast.LENGTH_LONG).show()
    a.startActivity(intent)
}


/** «сегодня в 03:01», «вчера в 03:01» или «29.12 03:01». */
fun whenText(ctx: android.content.Context, t: Long): String {
    val time = android.text.format.DateFormat.getTimeFormat(ctx).format(java.util.Date(t))
    val c = java.util.Calendar.getInstance().apply {
        set(java.util.Calendar.HOUR_OF_DAY, 0); set(java.util.Calendar.MINUTE, 0)
        set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
    }
    val today = c.timeInMillis
    c.add(java.util.Calendar.DAY_OF_YEAR, -1)
    return when {
        t >= today -> ctx.getString(R.string.day_today, time)
        t >= c.timeInMillis -> ctx.getString(R.string.day_yesterday, time)
        else -> java.text.SimpleDateFormat("dd.MM", java.util.Locale.ROOT).format(java.util.Date(t)) + " " + time
    }
}
