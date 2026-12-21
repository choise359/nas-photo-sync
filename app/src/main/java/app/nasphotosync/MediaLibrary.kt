package app.nasphotosync

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream

/** Режим «Источник»: чтение фото и видео из медиатеки телефона. */
object MediaLibrary {

    data class Folder(val path: String, val count: Int)

    class OpenedFile(val stream: InputStream, val size: Long, val mime: String, val name: String)

    private val kinds = listOf("image", "video")

    private fun collection(kind: String): Uri =
        if (kind == "video") MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    fun readPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        ) else arrayOf(
            Manifest.permission.READ_EXTERNAL_STORAGE,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )

    fun hasReadAccess(ctx: Context): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= 33)
            listOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
        else listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        return perms.all { granted(ctx, it) }
    }

    private fun granted(ctx: Context, p: String) =
        ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    /** Все папки с фото и видео на телефоне и сколько в них файлов. */
    fun folders(ctx: Context): List<Folder> {
        val counts = HashMap<String, Int>()
        for (kind in kinds) {
            ctx.contentResolver.query(
                collection(kind), arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val p = c.getString(0) ?: continue
                    counts[p] = (counts[p] ?: 0) + 1
                }
            }
        }
        return counts.map { Folder(it.key, it.value) }
            .sortedWith(compareBy<Folder>({ it.path != "DCIM/Camera/" }, { it.path.lowercase() }))
    }

    private fun inClause(n: Int) = List(n) { "?" }.joinToString(",")

    /** Список файлов в выбранных папках в виде JSON для получателя. */
    fun listJson(ctx: Context, folders: Set<String>): String {
        val arr = JSONArray()
        if (folders.isEmpty()) return arr.toString()
        val args = folders.toTypedArray()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        for (kind in kinds) {
            ctx.contentResolver.query(
                collection(kind), projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH} IN (${inClause(args.size)})", args, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!MediaTypes.isMedia(name)) continue
                    arr.put(
                        JSONObject()
                            .put("kind", kind)
                            .put("id", c.getLong(0))
                            .put("name", name)
                            .put("size", c.getLong(2))
                            .put("added", c.getLong(3) * 1000)
                            .put("modified", c.getLong(4) * 1000)
                    )
                }
            }
        }
        return arr.toString()
    }

    /** Открывает файл, только если он лежит в одной из раздаваемых папок. */
    fun open(ctx: Context, kind: String, id: Long, folders: Set<String>): OpenedFile? {
        if (kind !in kinds || folders.isEmpty()) return null
        val base = collection(kind)
        val args = arrayOf(id.toString()) + folders.toTypedArray()
        val (mime, name) = ctx.contentResolver.query(
            base, arrayOf(MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns._ID} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} IN (${inClause(folders.size)})",
            args, null
        )?.use { c ->
            if (c.moveToFirst()) (c.getString(0) ?: "application/octet-stream") to (c.getString(1) ?: str(R.string.file_generic)) else null
        } ?: return null

        var uri = ContentUris.withAppendedId(base, id)
        // Без этого Android вырезает геометки из EXIF при чтении.
        if (granted(ctx, Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            uri = MediaStore.setRequireOriginal(uri)
        }
        val afd = ctx.contentResolver.openAssetFileDescriptor(uri, "r") ?: return null
        return OpenedFile(afd.createInputStream(), afd.length, mime, name)
    }
}
