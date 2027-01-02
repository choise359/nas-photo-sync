package app.nasphotosync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.util.Calendar

/** Настройки подключения к NAS. */
data class NasConfig(
    val host: String,
    /** Путь до папки целиком: первая часть — общая папка, например homes/user/Photos. */
    val folder: String,
    val user: String,
    val password: String,
    val startDate: Long,
) {
    private val parts: List<String>
        get() = folder.trim().replace('\\', '/').split('/').filter { it.isNotBlank() }

    /** Общая папка (SMB-шара). */
    val share: String get() = parts.firstOrNull() ?: ""

    /** Путь внутри шары в формате SMB. */
    val smbPath: String get() = parts.drop(1).joinToString("\\")

    fun validate(): String? = validateConnection() ?: if (share.isEmpty()) str(R.string.field_folder) else null

    /** Для вкладки «Файлы»: папка не нужна, только адрес и логин. */
    fun validateConnection(): String? = when {
        host.isBlank() -> str(R.string.field_nas_address)
        user.isBlank() -> str(R.string.field_user)
        else -> null
    }
}

/** Настройки подключения к телефону-источнику (на получателе). Фильтра по дате нет. */
data class PhoneConfig(
    /** host:port, находится автоматически. */
    val address: String,
    val password: String,
) {
    fun validate(): String? = if (password.isBlank()) str(R.string.field_source_password) else null
}

object Prefs {
    const val TARGET_DIR = "DCIM/Camera"

    const val MODE_RECEIVER = "receiver"
    const val MODE_SOURCE = "source"

    const val SRC_NAS = "nas"
    const val SRC_PHONE = "p8"
    /** Вкладка «Файлы»: разовое копирование любых файлов с NAS в выбранную папку. */
    const val SRC_FILES = "files"

    private const val FILE = "config"

    @Volatile private var cached: SharedPreferences? = null

    private fun p(ctx: Context): SharedPreferences = cached ?: synchronized(this) {
        cached ?: try {
            EncryptedSharedPreferences.create(
                FILE,
                MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC),
                ctx.applicationContext,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        } catch (e: Exception) {
            ctx.applicationContext.getSharedPreferences(FILE + "_plain", Context.MODE_PRIVATE)
        }.also { cached = it }
    }

    fun startOfToday(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    // ---------- NAS ----------

    fun nas(ctx: Context): NasConfig {
        val p = p(ctx)
        // Версия 1.0 хранила шару и путь отдельно: склеиваем.
        val folder = p.getString("folder", null) ?: listOf(
            p.getString("share", "") ?: "", p.getString("path", "") ?: ""
        ).filter { it.isNotBlank() }.joinToString("/")
        return NasConfig(
            host = p.getString("host", "") ?: "",
            folder = folder,
            user = p.getString("user", "") ?: "",
            password = p.getString("password", "") ?: "",
            startDate = p.getLong("startDate", startOfToday()),
        )
    }

    fun saveNas(ctx: Context, c: NasConfig) {
        p(ctx).edit()
            .putString("host", c.host.trim())
            .putString("folder", c.folder.trim())
            .putString("user", c.user.trim())
            .putString("password", c.password)
            .putLong("startDate", c.startDate)
            .apply()
    }

    // ---------- Телефон-источник (на получателе) ----------

    fun phone(ctx: Context): PhoneConfig {
        val p = p(ctx)
        return PhoneConfig(
            address = p.getString("p8Address", "") ?: "",
            password = p.getString("p8Password", "") ?: "",
        )
    }

    fun savePhone(ctx: Context, c: PhoneConfig) {
        p(ctx).edit()
            .putString("p8Address", c.address.trim())
            .putString("p8Password", c.password.trim())
            .apply()
    }

    fun savePhoneAddress(ctx: Context, address: String) {
        p(ctx).edit().putString("p8Address", address).apply()
    }

    // ---------- Файлы ----------

    /** Папка телефона (дерево SAF), куда в последний раз копировали файлы. */
    fun filesTree(ctx: Context): String? = p(ctx).getString("filesTree", null)
    fun setFilesTree(ctx: Context, uri: String) = p(ctx).edit().putString("filesTree", uri).apply()

    // ---------- Режимы ----------

    // ===================== Пробуждение по Bluetooth и ночная синхронизация =====================

    /** Источник: включать раздачу по Bluetooth-сигналу получателя. */
    fun wakeListen(ctx: Context): Boolean = p(ctx).getBoolean("wakeListen", true)
    fun setWakeListen(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("wakeListen", on).apply()

    /** Источник: ждать сигнал только около времени ночной синхронизации получателя. */
    fun wakeWindowOnly(ctx: Context): Boolean = p(ctx).getBoolean("wakeWindowOnly", true)
    fun setWakeWindowOnly(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("wakeWindowOnly", on).apply()

    /** Время синхронизации получателя в минутах от полуночи; [PEER_UNKNOWN] или [PEER_NO_SCHEDULE]. */
    fun peerSyncMinute(ctx: Context): Int = p(ctx).getInt("peerSyncMinute", PEER_UNKNOWN)
    fun setPeerSyncMinute(ctx: Context, m: Int) = p(ctx).edit().putInt("peerSyncMinute", m).apply()
    const val PEER_UNKNOWN = -1
    const val PEER_NO_SCHEDULE = -2

    /** Получатель: будить источник по Bluetooth, если раздача на нём выключена. */
    fun wakeSend(ctx: Context): Boolean = p(ctx).getBoolean("wakeSend", true)
    fun setWakeSend(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("wakeSend", on).apply()

    /** Получатель: каждую ночь копировать новое с телефона-источника. */
    fun autoSync(ctx: Context): Boolean = p(ctx).getBoolean("autoSync", false)
    fun setAutoSync(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("autoSync", on).apply()

    /** Время ночной синхронизации, минуты от полуночи (по умолчанию 3:00). */
    fun autoSyncTime(ctx: Context): Int = p(ctx).getInt("autoSyncTime", 3 * 60)
    fun setAutoSyncTime(ctx: Context, minutes: Int) = p(ctx).edit().putInt("autoSyncTime", minutes).apply()

    /** Отдельное расписание копирования с NAS (SMB), не зависит от копирования с телефона. */
    fun autoSyncNas(ctx: Context): Boolean = p(ctx).getBoolean("autoSyncNas", false)
    fun setAutoSyncNas(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("autoSyncNas", on).apply()
    fun autoSyncNasTime(ctx: Context): Int = p(ctx).getInt("autoSyncNasTime", 2 * 60)
    fun setAutoSyncNasTime(ctx: Context, minutes: Int) = p(ctx).edit().putInt("autoSyncNasTime", minutes).apply()

    // ===================== Последнее успешное копирование =====================

    /** Ключ: вкладка получателя (nas, p8, files) или [LAST_SENT] на источнике. Время, мс и число файлов. */
    fun lastCopy(ctx: Context, key: String): Pair<Long, Int>? {
        val t = p(ctx).getLong("lastCopyAt_$key", 0L)
        return if (t == 0L) null else t to p(ctx).getInt("lastCopyFiles_$key", 0)
    }

    fun setLastCopy(ctx: Context, key: String, files: Int, at: Long = System.currentTimeMillis()) {
        p(ctx).edit().putLong("lastCopyAt_$key", at).putInt("lastCopyFiles_$key", files).apply()
    }

    const val LAST_SENT = "sent"

    /** Модель телефона-источника (например, «Pixel 8»): запоминаем при каждом подключении. */
    fun sourceName(ctx: Context): String? = p(ctx).getString("sourceName", null)
    fun setSourceName(ctx: Context, name: String) = p(ctx).edit().putString("sourceName", name).apply()

    fun mode(ctx: Context): String = p(ctx).getString("mode", MODE_RECEIVER) ?: MODE_RECEIVER
    fun setMode(ctx: Context, m: String) = p(ctx).edit().putString("mode", m).apply()

    fun receiverSource(ctx: Context): String = p(ctx).getString("source", SRC_NAS) ?: SRC_NAS
    fun setReceiverSource(ctx: Context, s: String) = p(ctx).edit().putString("source", s).apply()

    // ---------- Режим «Источник» ----------

    /** Пароль раздачи. При первом обращении создаётся случайный. */
    fun sourcePassword(ctx: Context): String = secret(ctx, "srcPassword")
    fun oldSourcePasswords(ctx: Context): Set<String> = oldSecrets(ctx, "srcPassword")
    fun newSourcePassword(ctx: Context): String = Codes.generate().also { replaceSecret(ctx, "srcPassword", it) }

    // ===================== Приём (Android TV) =====================

    /** Код, который телефон вводит один раз при первой отправке на это устройство. */
    fun receiveCode(ctx: Context): String = secret(ctx, "rxCode")
    fun oldReceiveCodes(ctx: Context): Set<String> = oldSecrets(ctx, "rxCode")
    fun newReceiveCode(ctx: Context): String = Codes.generate().also { replaceSecret(ctx, "rxCode", it) }

    @Synchronized
    private fun secret(ctx: Context, key: String): String {
        val p = p(ctx)
        val now = p.getString(key, null)?.takeIf { it.isNotBlank() }
        // Коды старых версий (6 цифр) один раз меняем на новые, с буквами
        val outdated = !p.getBoolean("$key.v2", false) && (now == null || Regex("\\d{6}").matches(now))
        if (now != null && !outdated) return now
        return Codes.generate().also { replaceSecret(ctx, key, it) }
    }

    /** Меняет код и запоминает прежний: старые устройства попробуют его сами, это не взлом. */
    @Synchronized
    private fun replaceSecret(ctx: Context, key: String, value: String) {
        val p = p(ctx)
        val now = p.getString(key, null)?.takeIf { it.isNotBlank() }
        val e = p.edit().putString(key, value).putBoolean("$key.v2", true)
        if (now != null && Codes.normalize(now) != Codes.normalize(value)) {
            val old = p.getString("$key.old", "").orEmpty().split('\n').filter { it.isNotEmpty() }
            e.putString("$key.old", (listOf(Codes.normalize(now)) + old).distinct().take(10).joinToString("\n"))
        }
        e.commit()
    }

    private fun oldSecrets(ctx: Context, key: String): Set<String> =
        p(ctx).getString("$key.old", "").orEmpty().split('\n').filter { it.isNotEmpty() }.toSet()

    /** Постоянный идентификатор этого устройства-получателя (по нему телефон помнит код). */
    fun receiverId(ctx: Context): String {
        val p = p(ctx)
        p.getString("rxId", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        p.edit().putString("rxId", id).apply()
        return id
    }

    /** Включён ли постоянный приём (на телевизоре — по умолчанию да). */
    fun receiveEnabled(ctx: Context): Boolean = p(ctx).getBoolean("rxEnabled", true)
    fun setReceiveEnabled(ctx: Context, on: Boolean) = p(ctx).edit().putBoolean("rxEnabled", on).apply()

    /** Получатель, к которому этот телефон уже привязан: код и последний адрес. */
    data class KnownReceiver(val id: String, val name: String, val code: String, val address: String)

    fun knownReceivers(ctx: Context): Map<String, KnownReceiver> {
        val raw = p(ctx).getString("rxKnown", null) ?: return emptyMap()
        return runCatching {
            val o = org.json.JSONObject(raw)
            o.keys().asSequence().associateWith { id ->
                val r = o.getJSONObject(id)
                KnownReceiver(id, r.optString("name"), r.optString("code"), r.optString("address"))
            }
        }.getOrDefault(emptyMap())
    }

    fun saveKnownReceiver(ctx: Context, r: KnownReceiver) {
        val all = knownReceivers(ctx).toMutableMap()
        all[r.id] = r
        val o = org.json.JSONObject()
        for ((id, k) in all) o.put(id, org.json.JSONObject().put("name", k.name).put("code", k.code).put("address", k.address))
        p(ctx).edit().putString("rxKnown", o.toString()).apply()
    }

    fun forgetReceiver(ctx: Context, id: String) {
        val all = knownReceivers(ctx).toMutableMap()
        if (all.remove(id) == null) return
        val o = org.json.JSONObject()
        for ((k, r) in all) o.put(k, org.json.JSONObject().put("name", r.name).put("code", r.code).put("address", r.address))
        p(ctx).edit().putString("rxKnown", o.toString()).apply()
    }

    fun setSourcePassword(ctx: Context, s: String) {
        if (s.isNotBlank() && s.trim() != sourcePassword(ctx)) replaceSecret(ctx, "srcPassword", s.trim())
    }

    /** Раздаваемые папки в формате MediaStore RELATIVE_PATH, например "DCIM/Camera/". */
    fun sourceFolders(ctx: Context): MutableSet<String> =
        HashSet(p(ctx).getStringSet("srcFolders", setOf("DCIM/Camera/")) ?: emptySet())

    fun setSourceFolders(ctx: Context, s: Set<String>) =
        p(ctx).edit().putStringSet("srcFolders", HashSet(s)).apply()
}
