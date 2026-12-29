package app.nasphotosync

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.InputStream

/** Сохраняет принятый файл в «Загрузки/SyncFile». Недописанный файл удаляется. */
object TvSaver {
    const val DIR = "SyncFile"

    fun save(ctx: Context, name: String, input: InputStream) {
        if (Build.VERSION.SDK_INT >= 29) saveMediaStore(ctx, name, input) else saveFile(name, input)
    }

    private fun saveMediaStore(ctx: Context, name: String, input: InputStream) {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, MediaTypes.mimeAny(name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + DIR + "/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException(str(R.string.err_mediastore_insert))
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException(str(R.string.err_open_write))
            out.use { input.copyTo(it, 256 * 1024) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    /** Android 9: пишем файл напрямую (нужно разрешение на память). */
    @Suppress("DEPRECATION")
    private fun saveFile(name: String, input: InputStream) {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IOException(str(R.string.err_create_file))
        var f = File(dir, name)
        var i = 2
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        while (f.exists()) f = File(dir, name.substring(0, dot) + " ($i)" + name.substring(dot)).also { i++ }
        try {
            f.outputStream().use { input.copyTo(it, 256 * 1024) }
        } catch (e: Exception) {
            f.delete()
            throw e
        }
    }
}
