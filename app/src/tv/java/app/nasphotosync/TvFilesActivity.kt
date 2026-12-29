package app.nasphotosync

import android.content.ContentUris
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.text.format.DateFormat
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import java.io.File

/**
 * Полученные файлы на телевизоре (Загрузки/SyncFile). На ТВ часто нет файлового менеджера,
 * поэтому список свой: OK — открыть в подходящем приложении, долгое OK — удалить.
 */
class TvFilesActivity : BaseActivity() {

    private data class Entry(val name: String, val size: Long, val time: Long, val uri: Uri, val mime: String, val file: File?)

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg))
            setPadding(dp(56), dp(32), dp(56), dp(24))
        }
        root.addView(TextView(this).apply {
            setText(R.string.tvf_title); textSize = 30f; setTextColor(getColor(R.color.ink))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = getString(R.string.tv_saved_to) + " · " + getString(R.string.tvf_hint)
            textSize = 16f; setTextColor(getColor(R.color.muted)); setPadding(0, dp(4), 0, dp(16))
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list); isFillViewport = true },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        list.removeAllViews()
        val items = load()
        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                setText(R.string.tvf_empty); textSize = 18f; setTextColor(getColor(R.color.muted))
            })
            return
        }
        val fmt = DateFormat.getMediumDateFormat(this)
        val tf = DateFormat.getTimeFormat(this)
        for (e in items) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_tv_row)
                setPadding(dp(20), dp(12), dp(20), dp(12))
                isFocusable = true
                isClickable = true
                isLongClickable = true
                setOnClickListener { open(e) }
                setOnLongClickListener { askDelete(e); true }
            }
            row.addView(TextView(this).apply {
                text = e.name; textSize = 18f; setTextColor(getColor(R.color.ink))
                isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            row.addView(TextView(this).apply {
                text = "${formatBytes(e.size)} · ${fmt.format(e.time)} ${tf.format(e.time)}"
                textSize = 14f; setTextColor(getColor(R.color.muted))
            })
            list.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = dp(8) })
        }
        list.getChildAt(0)?.requestFocus()
    }

    /** Файлы в «Загрузки/SyncFile», новые сверху. */
    private fun load(): List<Entry> {
        if (Build.VERSION.SDK_INT >= 29) {
            val out = ArrayList<Entry>()
            val path = Environment.DIRECTORY_DOWNLOADS + "/" + TvSaver.DIR + "/"
            runCatching {
                contentResolver.query(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.DATE_MODIFIED, MediaStore.MediaColumns.MIME_TYPE),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=?", arrayOf(path),
                    "${MediaStore.MediaColumns.DATE_MODIFIED} DESC",
                )?.use { c ->
                    while (c.moveToNext()) {
                        val uri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
                        val name = c.getString(1) ?: continue
                        out.add(Entry(name, c.getLong(2), c.getLong(3) * 1000, uri, c.getString(4) ?: MediaTypes.mimeAny(name), null))
                    }
                }
            }
            return out
        }
        @Suppress("DEPRECATION")
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), TvSaver.DIR)
        return (dir.listFiles() ?: emptyArray()).filter { it.isFile && !it.name.endsWith(".part") }
            .sortedByDescending { it.lastModified() }
            .map { f ->
                val uri = FileProvider.getUriForFile(this, "$packageName.updates", f)
                Entry(f.name, f.length(), f.lastModified(), uri, MediaTypes.mimeAny(f.name), f)
            }
    }

    private fun open(e: Entry) {
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(e.uri, e.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(i) }.onFailure {
            // Не нашлось приложения под этот тип — пробуем «любой файл»
            runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(e.uri, "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
                .onFailure { Toast.makeText(this, R.string.tvf_no_app, Toast.LENGTH_LONG).show() }
        }
    }

    private fun askDelete(e: Entry) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.tvf_delete_confirm, e.name))
            .setPositiveButton(R.string.tvf_delete) { _, _ ->
                runCatching { if (e.file != null) e.file.delete() else contentResolver.delete(e.uri, null, null) }
                render()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
