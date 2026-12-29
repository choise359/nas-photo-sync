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

    /** Сохраняет файл и возвращает имя, под которым он лёг (при совпадении — «имя (2).ext»). */
    fun save(ctx: Context, name: String, input: InputStream): String =
        if (Build.VERSION.SDK_INT >= 29) saveMediaStore(ctx, name, input) else saveFile(name, input)

    /** «фото.jpg» → «фото (2).jpg», «фото (3).jpg»… */
    private fun numbered(name: String, i: Int): String {
        if (i <= 1) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        return name.substring(0, dot) + " ($i)" + name.substring(dot)
    }

    private fun saveMediaStore(ctx: Context, name: String, input: InputStream): String {
        val resolver = ctx.contentResolver
        val path = Environment.DIRECTORY_DOWNLOADS + "/" + DIR + "/"
        // Файл с таким именем уже есть (принят раньше, остался от прежней установки и т.п.):
        // Android не всегда сам подбирает новое имя и может отказать — тогда пробуем «имя (2)» и дальше.
        var uri: android.net.Uri? = null
        var lastError: Exception? = null
        for (i in 1..50) {
            val candidate = numbered(name, i)
            if (exists(ctx, path, candidate)) continue
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, candidate)
                put(MediaStore.MediaColumns.MIME_TYPE, MediaTypes.mimeAny(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = try {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            } catch (e: Exception) {
                lastError = e; null
            }
            if (uri != null) break
        }
        if (uri == null) throw IOException(lastError?.message ?: str(R.string.err_mediastore_insert))
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException(str(R.string.err_open_write))
            out.use { input.copyTo(it, 256 * 1024) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
        // Настоящее имя: система могла добавить « (1)» сама
        return runCatching {
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: name
    }

    /** Есть ли уже файл с таким именем в «Загрузки/SyncFile» (свой или видимый приложению). */
    private fun exists(ctx: Context, path: String, name: String): Boolean {
        val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "$DIR/$name")
        if (runCatching { f.exists() }.getOrDefault(false)) return true
        return runCatching {
            ctx.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                arrayOf(path, name), null,
            )?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }

    /** Android 9: пишем файл напрямую (нужно разрешение на память). */
    @Suppress("DEPRECATION")
    private fun saveFile(name: String, input: InputStream): String {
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
        return f.name
    }

    // ===================== Приём кусками (несколько потоков) =====================

    /**
     * Файл, который принимается кусками в произвольном порядке: каждый кусок пишется на своё место.
     * [write] можно вызывать из нескольких потоков сразу.
     */
    class Partial internal constructor(
        private val channel: java.nio.channels.FileChannel,
        private val closeable: java.io.Closeable,
        private val onFinish: () -> String,
        private val onAbort: () -> Unit,
    ) {
        @Volatile private var closed = false

        /** Пишет [len] байт из [input] начиная с позиции [offset]; [onBytes] — для прогресса. */
        fun write(offset: Long, len: Long, input: InputStream, onBytes: (Int) -> Unit) {
            val buf = ByteArray(256 * 1024)
            var pos = offset
            var left = len
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("connection closed")
                val bb = java.nio.ByteBuffer.wrap(buf, 0, n)
                while (bb.hasRemaining()) pos += channel.write(bb, pos)
                left -= n
                onBytes(n)
            }
        }

        /** Всё принято: файл получает своё имя и становится виден. Возвращает имя. */
        fun finish(): String {
            closed = true
            runCatching { channel.force(false) }
            runCatching { closeable.close() }
            return onFinish()
        }

        fun abort() {
            if (closed) return
            closed = true
            runCatching { closeable.close() }
            onAbort()
        }
    }

    /** Создаёт файл для приёма кусками (имя при совпадении — «имя (2).ext»). */
    fun begin(ctx: Context, name: String, size: Long): Partial =
        if (Build.VERSION.SDK_INT >= 29) beginMediaStore(ctx, name, size) else beginFile(name, size)

    private fun beginMediaStore(ctx: Context, name: String, size: Long): Partial {
        val resolver = ctx.contentResolver
        val path = Environment.DIRECTORY_DOWNLOADS + "/" + DIR + "/"
        var uri: android.net.Uri? = null
        var lastError: Exception? = null
        for (i in 1..50) {
            val candidate = numbered(name, i)
            if (exists(ctx, path, candidate)) continue
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, candidate)
                put(MediaStore.MediaColumns.MIME_TYPE, MediaTypes.mimeAny(name))
                put(MediaStore.MediaColumns.RELATIVE_PATH, path)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = try { resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) } catch (e: Exception) { lastError = e; null }
            if (uri != null) break
        }
        val u = uri ?: throw IOException(lastError?.message ?: str(R.string.err_mediastore_insert))
        val pfd = try {
            resolver.openFileDescriptor(u, "rw") ?: throw IOException(str(R.string.err_open_write))
        } catch (e: Exception) {
            runCatching { resolver.delete(u, null, null) }; throw e
        }
        val out = java.io.FileOutputStream(pfd.fileDescriptor)
        val ch = out.channel
        return Partial(ch, java.io.Closeable { runCatching { out.close() }; pfd.close() },
            onFinish = {
                resolver.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                runCatching {
                    resolver.query(u, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }.getOrNull() ?: name
            },
            onAbort = { runCatching { resolver.delete(u, null, null) } },
        )
    }

    @Suppress("DEPRECATION")
    private fun beginFile(name: String, size: Long): Partial {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), DIR)
        if (!dir.exists() && !dir.mkdirs()) throw IOException(str(R.string.err_create_file))
        var i = 1
        var f = File(dir, name)
        while (f.exists() || File(dir, f.name + ".part").exists()) f = File(dir, numbered(name, ++i))
        val part = File(dir, f.name + ".part")
        val raf = java.io.RandomAccessFile(part, "rw")
        runCatching { raf.setLength(size) }
        val target = f
        return Partial(raf.channel, raf,
            onFinish = { if (!part.renameTo(target)) throw IOException(str(R.string.err_create_file)); target.name },
            onAbort = { part.delete() },
        )
    }
}
