package app.nasphotosync

import android.content.Context
import java.security.SecureRandom
import java.util.Locale

/** Коды и пароли: 6 знаков, латинские буквы и цифры, регистр не важен. */
object Codes {
    /** Без похожих знаков: 0 и o, 1, l и i. */
    private const val ALPHABET = "abcdefghjkmnpqrstuvwxyz23456789"
    const val LENGTH = 6

    fun generate(): String {
        val r = SecureRandom()
        return String(CharArray(LENGTH) { ALPHABET[r.nextInt(ALPHABET.length)] })
    }

    /** Без пробелов и регистра: «K7M 3XD» и «k7m3xd» — одно и то же. */
    fun normalize(s: String): String = s.filterNot { it.isWhitespace() }.lowercase(Locale.ROOT)

    /** Для показа на экране: «k7m 3xd». */
    fun pretty(s: String): String = if (s.length == LENGTH) s.chunked(3).joinToString(" ") else s
}

/**
 * Защита кода от перебора: после [MAX_FAILS] неверных кодов (со всех устройств вместе)
 * больше никого не пускает и вызывает [onAbuse] — сервер надо выключить.
 * Верный код обнуляет счёт только своего устройства.
 */
class AuthGuard(
    private val ctx: Context,
    private val password: () -> String,
    /** Прежние коды: ранее подключённые устройства пробуют их сами, это не перебор. */
    private val oldPasswords: () -> Set<String>,
    /** Вызывается один раз с адресом, с которого пришёл последний неверный код. */
    private val onAbuse: (String) -> Unit,
) {
    enum class Result { OK, BAD, LOCKED }

    companion object {
        const val MAX_FAILS = 3
    }

    private val fails = HashMap<String, Int>()
    private var tripped = false

    @Synchronized
    fun check(ip: String, token: String?): Result {
        if (tripped) return Result.LOCKED
        val t = Codes.normalize(token ?: "")
        if (t.isEmpty()) return Result.BAD // запрос вовсе без кода — это не попытка подбора
        if (t == Codes.normalize(password())) {
            fails.remove(ip)
            return Result.OK
        }
        if (t in oldPasswords()) return Result.BAD
        fails[ip] = (fails[ip] ?: 0) + 1
        AppLog.add(ctx, str(R.string.log_auth_failed, ip))
        if (fails.values.sum() < MAX_FAILS) return Result.BAD
        tripped = true
        AppLog.add(ctx, str(R.string.log_auth_abuse, ip))
        onAbuse(ip)
        return Result.LOCKED
    }
}
