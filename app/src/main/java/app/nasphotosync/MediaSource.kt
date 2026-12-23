package app.nasphotosync

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** Файл в источнике (NAS или телефон). */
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

/** Сколько папок просмотрено и файлов найдено — для живого прогресса проверки. */
class WalkProgress {
    val dirs = java.util.concurrent.atomic.AtomicInteger()
    val files = java.util.concurrent.atomic.AtomicInteger()
    /** Подпапки, которые не удалось открыть (нет доступа и т.п.): их пропускаем. */
    val skipped = java.util.concurrent.atomic.AtomicInteger()
}

/** Откуда копируем: NAS по SMB или телефон-источник по Wi‑Fi. */
interface MediaSource : Closeable {
    val progress: WalkProgress

    fun walk(isCancelled: () -> Boolean, onFile: (RemoteFile) -> Unit)
    fun <T> read(f: RemoteFile, block: (InputStream) -> T): T
}

class AuthException(msg: String) : IOException(msg)

/** Не заполнено обязательное поле настроек. */
class NotFilledException(val field: String) : IOException(str(R.string.err_not_filled, field))

object Sources {
    /** «с NAS» / «с телефона» */
    fun from(kind: String) = str(if (kind == Prefs.SRC_PHONE) R.string.from_phone else R.string.from_nas)
    /** «к NAS» / «к телефону» */
    fun to(kind: String) = str(if (kind == Prefs.SRC_PHONE) R.string.to_phone else R.string.to_nas)

    /** Открывает источник и возвращает его вместе с датой фильтра. */
    suspend fun open(ctx: Context, kind: String): Pair<MediaSource, Long> = withContext(Dispatchers.IO) {
        if (kind == Prefs.SRC_PHONE) openPhone(ctx) else {
            val c = Prefs.nas(ctx)
            c.validate()?.let { throw NotFilledException(it) }
            SmbSource(c) to c.startDate
        }
    }

    private suspend fun openPhone(ctx: Context): Pair<MediaSource, Long> {
        val c = Prefs.phone(ctx)
        c.validate()?.let { throw NotFilledException(it) }

        // Сохранённый адрес из другой сети (например, с точки доступа) даже не пробуем.
        var address = c.address.trim().takeIf { it.isNotEmpty() && Discovery.inOurNetwork(ctx, it) }
        val src = address?.let { a ->
            try {
                PhoneSource(a, c.password).also { it.check() }
            } catch (e: AuthException) {
                throw e
            } catch (e: IOException) {
                null
            }
        } ?: run {
            // Адрес сменился или неизвестен: ищем телефон через mDNS, а если не вышло — перебором своей сети.
            val tried = address
            val found = Discovery.find(ctx, 4_000)?.takeIf { it != tried }
                ?: Discovery.scan(ctx)?.takeIf { it != tried }
                ?: throw IOException(NOT_FOUND)
            address = found
            PhoneSource(found, c.password).also { it.check() }
        }
        Prefs.savePhoneAddress(ctx, address!!)
        return src to 0L // у телефона нет фильтра по дате
    }

    private val NOT_FOUND get() = str(R.string.err_source_not_found)
}
