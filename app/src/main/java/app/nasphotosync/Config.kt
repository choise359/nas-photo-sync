package app.nasphotosync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.util.Calendar

/** Настройки подключения к NAS и фильтр по дате. */
data class Config(
    val host: String,
    val share: String,
    val path: String,
    val user: String,
    val password: String,
    val domain: String,
    /** Копировать только файлы, появившиеся на NAS начиная с этого момента (мс, локальная полночь). */
    val startDate: Long,
) {
    /** Путь внутри шары в формате SMB: без ведущего слэша, через обратный слэш. */
    val smbPath: String
        get() = path.trim().replace('/', '\\').trim('\\')

    fun validate(): String? = when {
        host.isBlank() -> "не указан адрес NAS"
        share.isBlank() -> "не указана общая папка (шара)"
        user.isBlank() -> "не указан пользователь"
        else -> null
    }

    companion object {
        /** Куда кладём файлы на телефоне. Папка камеры: её Google Фото выгружает без ограничений. */
        const val TARGET_DIR = "DCIM/Camera"

        fun startOfToday(): Long = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }
}

object ConfigStore {
    private const val FILE = "config"

    private fun prefs(ctx: Context): SharedPreferences = try {
        EncryptedSharedPreferences.create(
            FILE,
            MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
            ctx,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        // Если хранилище ключей сломалось, не падаем, а используем обычные приватные настройки.
        ctx.getSharedPreferences(FILE + "_plain", Context.MODE_PRIVATE)
    }

    fun load(ctx: Context): Config {
        val p = prefs(ctx)
        return Config(
            host = p.getString("host", "") ?: "",
            share = p.getString("share", "") ?: "",
            path = p.getString("path", "") ?: "",
            user = p.getString("user", "") ?: "",
            password = p.getString("password", "") ?: "",
            domain = p.getString("domain", "") ?: "",
            startDate = p.getLong("startDate", Config.startOfToday()),
        )
    }

    fun save(ctx: Context, c: Config) {
        prefs(ctx).edit()
            .putString("host", c.host.trim())
            .putString("share", c.share.trim())
            .putString("path", c.path.trim())
            .putString("user", c.user.trim())
            .putString("password", c.password)
            .putString("domain", c.domain.trim())
            .putLong("startDate", c.startDate)
            .apply()
    }
}
