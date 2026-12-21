package app.nasphotosync

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import java.io.IOException
import java.io.InputStream

/** Записывает файл в общую медиатеку (DCIM/Camera), чтобы его сразу увидели галерея и Google Фото. */
object MediaStoreWriter {

    fun save(ctx: Context, targetDir: String, f: RemoteFile, input: InputStream): Uri {
        val resolver = ctx.contentResolver
        val mime = MediaTypes.mime(f.name)
        val collection = if (MediaTypes.isVideo(f.name))
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, targetDir.trimEnd('/') + "/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            // Запасная дата съёмки. Если в файле есть EXIF/метаданные, система возьмёт их.
            put(MediaStore.MediaColumns.DATE_TAKEN, f.modified)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("не удалось создать запись в медиатеке")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("не удалось открыть файл на запись")
            out.use { input.copyTo(it, 256 * 1024) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return uri
        } catch (e: Exception) {
            // Недописанный файл не оставляем.
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }
}
