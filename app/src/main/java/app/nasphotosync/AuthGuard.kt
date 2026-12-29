package app.nasphotosync

import android.content.Context
import android.os.SystemClock

/**
 * Защита пароля от перебора: после [MAX_FAILS_PER_IP] неверных попыток адрес закрыт на [LOCK_MS],
 * после [MAX_FAILS_TOTAL] всего вызывается [onAbuse] (сервер надо выключить).
 */
class AuthGuard(
    private val ctx: Context,
    private val password: () -> String,
    private val onAbuse: () -> Unit,
) {
    enum class Result { OK, BAD, LOCKED }

    companion object {
        private const val MAX_FAILS_PER_IP = 5
        private const val LOCK_MS = 15 * 60 * 1000L
        private const val MAX_FAILS_TOTAL = 20
    }

    private val fails = HashMap<String, Int>()
    private val lockedUntil = HashMap<String, Long>()
    private var totalFails = 0

    @Synchronized
    fun check(ip: String, token: String?): Result {
        val now = SystemClock.elapsedRealtime()
        if ((lockedUntil[ip] ?: 0) > now) return Result.LOCKED
        if (token != null && token == password()) {
            fails.remove(ip)
            return Result.OK
        }
        val n = (fails[ip] ?: 0) + 1
        fails[ip] = n
        totalFails++
        AppLog.add(ctx, str(R.string.log_auth_failed, ip))
        if (n >= MAX_FAILS_PER_IP) lockedUntil[ip] = now + LOCK_MS
        if (totalFails >= MAX_FAILS_TOTAL) {
            AppLog.add(ctx, str(R.string.log_auth_abuse))
            onAbuse()
        }
        return Result.BAD
    }
}
