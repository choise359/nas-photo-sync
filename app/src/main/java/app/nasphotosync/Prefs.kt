package app.nasphotosync

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import java.security.SecureRandom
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

    fun mode(ctx: Context): String = p(ctx).getString("mode", MODE_RECEIVER) ?: MODE_RECEIVER
    fun setMode(ctx: Context, m: String) = p(ctx).edit().putString("mode", m).apply()

    fun receiverSource(ctx: Context): String = p(ctx).getString("source", SRC_NAS) ?: SRC_NAS
    fun setReceiverSource(ctx: Context, s: String) = p(ctx).edit().putString("source", s).apply()

    // ---------- Режим «Источник» ----------

    /** Пароль раздачи. При первом обращении создаётся случайный из 6 цифр. */
    fun sourcePassword(ctx: Context): String {
        val p = p(ctx)
        p.getString("srcPassword", null)?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = (100000 + SecureRandom().nextInt(900000)).toString()
        p.edit().putString("srcPassword", generated).apply()
        return generated
    }

    // ===================== Приём (Android TV) =====================

    /** Код, который телефон вводит один раз при первой отправке на это устройство. */
    fun receiveCode(ctx: Context): String {
        val p = p(ctx)
        p.getString("rxCode", null)?.takeIf { it.isNotBlank() }?.let { return it }
        return newReceiveCode(ctx)
    }

    fun newReceiveCode(ctx: Context): String {
        val generated = (100000 + SecureRandom().nextInt(900000)).toString()
        p(ctx).edit().putString("rxCode", generated).apply()
        return generated
    }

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
        if (s.isNotBlank()) p(ctx).edit().putString("srcPassword", s.trim()).apply()
    }

    /** Раздаваемые папки в формате MediaStore RELATIVE_PATH, например "DCIM/Camera/". */
    fun sourceFolders(ctx: Context): MutableSet<String> =
        HashSet(p(ctx).getStringSet("srcFolders", setOf("DCIM/Camera/")) ?: emptySet())

    fun setSourceFolders(ctx: Context, s: Set<String>) =
        p(ctx).edit().putStringSet("srcFolders", HashSet(s)).apply()
}
