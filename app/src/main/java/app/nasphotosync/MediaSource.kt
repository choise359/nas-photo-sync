package app.nasphotosync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Файл в источнике (NAS или Pixel 8). */
data class RemoteFile(
    /** Уникальный ключ для базы скопированного. Для NAS — путь внутри шары. */
    val key: String,
    /** Как найти файл в источнике. */
    val locator: String,
    val name: String,
    val size: Long,
    /** Время изменения. */
    val modified: Long,
    /** Когда файл появился в источнике (по этой дате работает фильтр). */
    val arrived: Long,
)

/** Откуда копируем: NAS по SMB или Pixel 8 по Wi‑Fi. */
interface MediaSource : Closeable {
    fun walk(isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit)
    fun <T> read(f: RemoteFile, block: (InputStream) -> T): T
}

class AuthException(msg: String) : IOException(msg)

object Sources {
    fun label(kind: String) = if (kind == Prefs.SRC_PHONE) "Pixel 8" else "NAS"

    /** Открывает источник и возвращает его вместе с датой фильтра. */
    suspend fun open(ctx: Context, kind: String): Pair<MediaSource, Long> = withContext(Dispatchers.IO) {
        if (kind == Prefs.SRC_PHONE) openPhone(ctx) else {
            val c = Prefs.nas(ctx)
            c.validate()?.let { throw IOException("не заполнено: $it") }
            SmbSource(c) to c.startDate
        }
    }

    private suspend fun openPhone(ctx: Context): Pair<MediaSource, Long> {
        val c = Prefs.phone(ctx)
        c.validate()?.let { throw IOException("не заполнено: $it") }

        var address = c.address.trim()
        if (address.isEmpty()) {
            address = Discovery.find(ctx) ?: throw IOException(NOT_FOUND)
        }
        val src = try {
            PhoneSource(address, c.password).also { it.check() }
        } catch (e: AuthException) {
            throw e
        } catch (e: IOException) {
            // Адрес мог смениться: ищем Pixel 8 заново.
            val found = Discovery.find(ctx)
            if (found == null || found == address) throw IOException(NOT_FOUND + "\n(${e.message})")
            address = found
            PhoneSource(address, c.password).also { it.check() }
        }
        Prefs.savePhoneAddress(ctx, address)
        return src to c.startDate
    }

    private const val NOT_FOUND =
        "Pixel 8 не найден. Проверь, что на нём включена раздача и оба телефона в одной Wi‑Fi сети."
}
