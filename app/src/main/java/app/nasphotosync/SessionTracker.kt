package app.nasphotosync

import android.os.SystemClock
import androidx.lifecycle.MutableLiveData

/** Что видит источник о текущем (или последнем) получателе. */
data class SessionInfo(
    val ip: String,
    val device: String?,
    val files: Int,
    val bytes: Long,
    /** "12/340" от получателя, если он его прислал. */
    val progress: String?,
    val current: String?,
    val speed: Long,
    /** Последняя активность, мс (elapsedRealtime). */
    val lastActivity: Long,
)

/**
 * Счётчики раздачи для экрана источника. Сессия начинается заново, когда получатель
 * после запроса списка забирает первый файл (то есть начинает новое копирование).
 */
object SessionTracker {
    val session = MutableLiveData<SessionInfo?>(null)

    private var ip = ""
    private var device: String? = null
    private var files = 0
    private var bytes = 0L
    private var progress: String? = null
    private var current: String? = null
    private var speed = 0.0
    private var last = 0L
    private var resetPending = true
    private var tickTime = 0L
    private var tickBytes = 0L
    /** Когда получатель последний раз запрашивал список и когда последний раз качал файл. */
    private var lastList = 0L
    private var lastFile = 0L

    /** Последний запрос списка и последняя передача файла (elapsedRealtime), 0 — не было. */
    @Synchronized
    fun lastListAndFile(): Pair<Long, Long> = lastList to lastFile

    /** Время последнего обращения получателя (elapsedRealtime), 0 — никто не подключался. */
    @Synchronized
    fun lastActivity(): Long = last

    @Synchronized
    fun clear() {
        ip = ""; device = null; files = 0; bytes = 0; progress = null; current = null
        speed = 0.0; last = 0; resetPending = true; lastList = 0; lastFile = 0
        session.postValue(null)
    }

    @Synchronized
    fun onList(clientIp: String, clientDevice: String?) {
        if (clientIp != ip) resetPending = true
        resetPending = true
        ip = clientIp
        device = clientDevice ?: device
        last = SystemClock.elapsedRealtime()
        lastList = last
        publish()
    }

    @Synchronized
    fun onFileStart(clientIp: String, clientDevice: String?, name: String, hint: String?) {
        val now = SystemClock.elapsedRealtime()
        if (resetPending || clientIp != ip) {
            files = 0; bytes = 0; speed = 0.0
            tickTime = now; tickBytes = 0
            resetPending = false
        }
        ip = clientIp
        device = clientDevice ?: device
        current = name
        progress = hint
        last = now
        lastFile = now
        publish()
    }

    @Synchronized
    fun onBytes(n: Int) {
        bytes += n
        val now = SystemClock.elapsedRealtime()
        last = now
        lastFile = now
        val dt = now - tickTime
        if (dt >= 1000) {
            val inst = (bytes - tickBytes) * 1000.0 / dt
            speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
            tickTime = now
            tickBytes = bytes
            publish()
        }
    }

    @Synchronized
    fun onFileDone(complete: Boolean) {
        if (complete) {
            files++
            Prefs.setLastCopy(App.ctx, Prefs.LAST_SENT, files)
        }
        last = SystemClock.elapsedRealtime()
        lastFile = last
        publish()
    }

    private fun publish() {
        session.postValue(SessionInfo(ip, device, files, bytes, progress, current, speed.toLong(), last))
    }
}
