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
        val src = address?.takeIf { portOpen(it) }?.let { a -> // порт закрыт — не ждём долгого таймаута
            try {
                PhoneSource(a, c.password).also { it.check() }
            } catch (e: AuthException) {
                throw e
            } catch (e: IOException) {
                null
            }
        } ?: run {
            // По прежнему адресу никто не ответил — скорее всего, раздача на источнике выключена.
            // Сигнал по Bluetooth подаём сразу, а пока источник просыпается, ищем его в сети.
            val tried = address
            val woke = Prefs.wakeSend(ctx) && WakeBle.advertise(ctx, c.password)
            val found = Discovery.find(ctx, if (woke) 2_000 else 4_000)?.takeIf { it != tried || woke }
                ?: (if (woke) waitForSource(ctx, c.password, tried) else null)
                ?: Discovery.scan(ctx)?.takeIf { it != tried || woke }
                ?: throw IOException(NOT_FOUND)
            address = found
            PhoneSource(found, c.password).also { it.check() }
        }
        Prefs.savePhoneAddress(ctx, address!!)
        return src to 0L // у телефона нет фильтра по дате
    }

    /**
     * Источник разбужен по Bluetooth: до 40 секунд каждые полторы секунды проверяем прежний адрес
     * (обычно он включается там же), а раз в несколько секунд — mDNS.
     */
    private suspend fun waitForSource(ctx: Context, password: String, tried: String?): String? {
        val until = android.os.SystemClock.elapsedRealtime() + 40_000
        var round = 0
        while (android.os.SystemClock.elapsedRealtime() < until) {
            kotlinx.coroutines.delay(1_500)
            tried?.let { a -> if (portOpen(a) && runCatching { PhoneSource(a, password).check() }.isSuccess) return a }
            if (++round % 3 == 0) Discovery.find(ctx, 1_500)?.let { return it }
        }
        return null
    }

    /** Быстрая проверка, слушает ли кто-то порт (без долгого ожидания ответа). */
    private fun portOpen(address: String): Boolean = runCatching {
        val host = address.substringBeforeLast(':')
        val port = address.substringAfterLast(':').toIntOrNull() ?: 8765
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), 700) }
        true
    }.getOrDefault(false)

    private val NOT_FOUND get() = str(R.string.err_source_not_found)
}
