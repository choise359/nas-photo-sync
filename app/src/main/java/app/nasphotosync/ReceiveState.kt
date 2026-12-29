package app.nasphotosync

import android.os.SystemClock
import androidx.lifecycle.MutableLiveData

/** Что сейчас происходит с приёмом — для экрана телевизора. */
object ReceiveState {
    data class Transfer(val name: String, val device: String, val bytes: Long, val total: Long, val speed: Long)
    data class Received(val name: String, val size: Long, val device: String, val time: Long)

    /** Адрес, на котором идёт приём; null — выключен. */
    val listening = MutableLiveData<String?>(null)
    val transfer = MutableLiveData<Transfer?>(null)
    val recent = MutableLiveData<List<Received>>(emptyList())

    private var cur: Transfer? = null
    @Volatile private var last = SystemClock.elapsedRealtime()

    /** Когда последний раз что-то происходило (для автовыключения на телефоне). */
    fun lastActivity(): Long = last
    fun touch() { last = SystemClock.elapsedRealtime() }
    private var tick = 0L
    private var tickBytes = 0L
    private var speed = 0.0

    @Synchronized
    fun start(name: String, device: String, total: Long) {
        touch()
        cur = Transfer(name, device, 0, total, 0)
        tick = SystemClock.elapsedRealtime(); tickBytes = 0; speed = 0.0
        transfer.postValue(cur)
    }

    @Synchronized
    fun bytes(n: Int) {
        val c = cur ?: return
        val b = c.bytes + n
        last = SystemClock.elapsedRealtime()
        val now = SystemClock.elapsedRealtime()
        val dt = now - tick
        if (dt >= 1000) {
            val inst = (b - tickBytes) * 1000.0 / dt
            speed = if (speed == 0.0) inst else speed * 0.6 + inst * 0.4
            tick = now; tickBytes = b
            cur = c.copy(bytes = b, speed = speed.toLong())
            transfer.postValue(cur)
        } else {
            cur = c.copy(bytes = b)
        }
    }

    @Synchronized
    /** [savedName] — имя, под которым файл лёг (могло стать «имя (2).ext»). */
    fun finish(ok: Boolean, savedName: String? = null) {
        touch()
        val c = cur
        cur = null
        transfer.postValue(null)
        if (ok && c != null) {
            val list = listOf(Received(savedName ?: c.name, c.total, c.device, System.currentTimeMillis())) + (recent.value ?: emptyList())
            recent.postValue(list.take(8))
        }
    }
}
