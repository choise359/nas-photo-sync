package app.nasphotosync

import java.util.Calendar

import android.Manifest
import android.app.PendingIntent
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.SystemClock
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Пробуждение телефона-источника по Bluetooth.
 *
 * Получатель (Pixel 5) несколько секунд подаёт короткий BLE-сигнал. Источник (Pixel 8) ловит его
 * в фоне — сканирует сам Bluetooth-чип и будит приложение только при совпадении — и включает раздачу.
 * Сигнал подписан паролем раздачи и текущей минутой: чужой телефон раздачу не включит,
 * а записанный сигнал через пару минут уже не подходит.
 */
object WakeBle {
    val SERVICE: ParcelUuid = ParcelUuid.fromString("6b1f5a10-5f3e-4c2e-9d3a-53796e6346f1")
    private const val TOKEN_LEN = 8
    private const val ADVERTISE_MS = 30_000L

    private fun minute() = System.currentTimeMillis() / 60_000

    /** Подпись: первые 8 байт HMAC-SHA256(пароль, номер минуты). */
    private fun token(password: String, minute: Long): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Codes.normalize(password).toByteArray(), "HmacSHA256"))
        val msg = ByteArray(8) { i -> (minute ushr (56 - i * 8)).toByte() }
        return mac.doFinal(msg).copyOf(TOKEN_LEN)
    }

    /** Подходит ли подпись к паролю (с запасом ±2 минуты на расхождение часов). */
    fun verify(password: String, data: ByteArray?): Boolean {
        if (data == null || data.size < TOKEN_LEN || password.isBlank()) return false
        val m = minute()
        return (-2L..2L).any { token(password, m + it).contentEquals(data.copyOf(TOKEN_LEN)) }
    }

    private fun adapter(ctx: Context) = ctx.getSystemService(BluetoothManager::class.java)?.adapter

    private fun granted(ctx: Context, perm: String) =
        ctx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    /** Разрешения, которые нужно спросить у пользователя (Android 12+). */
    val advertisePermission = Manifest.permission.BLUETOOTH_ADVERTISE
    val scanPermission = Manifest.permission.BLUETOOTH_SCAN

    fun canAdvertise(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 31 && granted(ctx, advertisePermission) && adapter(ctx)?.isEnabled == true

    fun canScan(ctx: Context): Boolean =
        Build.VERSION.SDK_INT >= 31 && granted(ctx, scanPermission) && adapter(ctx)?.isEnabled == true

    // ===================== Получатель: подать сигнал =====================

    /** Подаёт сигнал «включи раздачу» на [ADVERTISE_MS]. false — Bluetooth выключен или нет разрешения. */
    @android.annotation.SuppressLint("MissingPermission")
    fun advertise(ctx: Context, password: String): Boolean {
        val why = when {
            Build.VERSION.SDK_INT < 31 -> "Android < 12"
            !granted(ctx, advertisePermission) -> str(R.string.log_wake_no_permission)
            adapter(ctx)?.isEnabled != true -> str(R.string.log_wake_bt_off)
            password.isBlank() -> str(R.string.log_wake_no_password)
            else -> null
        }
        if (why != null) { AppLog.add(ctx, str(R.string.log_wake_skip, why)); return false }
        val adv = adapter(ctx)?.bluetoothLeAdvertiser
            ?: run { AppLog.add(ctx, str(R.string.log_wake_skip, "no BLE advertiser")); return false }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            // Сам чип выключит сигнал через 30 с, даже если приложение к тому времени закрыто.
            // Раньше стоял 0 (без срока): если система закрывала приложение раньше, сигнал со старой
            // подписью шёл бесконечно, и источник писал «пароль не совпал» каждую секунду.
            .setTimeout(ADVERTISE_MS.toInt())
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceData(SERVICE, token(password, minute()))
            .build()
        val cb = object : AdvertiseCallback() {
            override fun onStartFailure(errorCode: Int) {
                AppLog.add(ctx, str(R.string.log_wake_failed, errorCode))
            }
        }
        return runCatching {
            adv.startAdvertising(settings, data, cb)
            AppLog.add(ctx, str(R.string.log_wake_sent))
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { adv.stopAdvertising(cb) } }, ADVERTISE_MS)
            true
        }.getOrDefault(false)
    }

    // ===================== Источник: ждать сигнал =====================

    private fun scanIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 7, Intent(ctx, WakeReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

    /**
     * Включает фоновое ожидание сигнала. Работает и при закрытом приложении,
     * до перезагрузки или выключения Bluetooth (после них включаем снова).
     */
    @android.annotation.SuppressLint("MissingPermission")
    fun listen(ctx: Context): Boolean {
        val why = when {
            Build.VERSION.SDK_INT < 31 -> "Android < 12"
            !granted(ctx, scanPermission) -> str(R.string.log_wake_no_permission)
            adapter(ctx)?.isEnabled != true -> str(R.string.log_wake_bt_off)
            else -> null
        }
        if (why != null) { logOnce(ctx, str(R.string.log_listen_skip, why)); return false }
        val scanner = adapter(ctx)?.bluetoothLeScanner ?: return false
        val filter = ScanFilter.Builder().setServiceData(SERVICE, ByteArray(0)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED) // чаще слушает — быстрее просыпается
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()
        val r = runCatching { scanner.startScan(listOf(filter), settings, scanIntent(ctx)) }
        val ok = r.getOrNull() == 0
        logOnce(ctx, if (ok) str(R.string.log_listen_on) else str(R.string.log_listen_skip, r.exceptionOrNull()?.message ?: "code ${r.getOrNull()}"))
        return ok
    }

    @Volatile private var lastLog = ""
    /** Одинаковую запись подряд не повторяем: listen вызывается при каждом открытии приложения. */
    private fun logOnce(ctx: Context, msg: String) {
        if (msg == lastLog) return
        lastLog = msg
        AppLog.add(ctx, msg)
    }

    @android.annotation.SuppressLint("MissingPermission")
    fun stopListening(ctx: Context) {
        if (Build.VERSION.SDK_INT < 31 || !granted(ctx, scanPermission)) return
        runCatching { adapter(ctx)?.bluetoothLeScanner?.stopScan(scanIntent(ctx)) }
    }

    // ===================== Окно ожидания =====================

    /** Ждём сигнал за 15 минут до синхронизации получателя и час после. */
    const val WINDOW_BEFORE = 15
    const val WINDOW_AFTER = 60

    /** Начало и конец окна в минутах от полуночи, или null — ждём всегда. */
    fun window(ctx: Context): Pair<Int, Int>? {
        if (!Prefs.wakeWindowOnly(ctx)) return null
        val t = Prefs.peerSyncMinute(ctx).takeIf { it >= 0 } ?: return null
        return Math.floorMod(t - WINDOW_BEFORE, 1440) to (t + WINDOW_AFTER) % 1440
    }

    private fun nowMinute(): Int = Calendar.getInstance().let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }

    private fun inWindow(w: Pair<Int, Int>, m: Int) =
        Math.floorMod(m - w.first, 1440) < Math.floorMod(w.second - w.first, 1440)

    /** Ближайший момент (мс от 1970), когда часы покажут [minute]. */
    private fun nextAt(minute: Int): Long {
        val now = Calendar.getInstance()
        return (now.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, minute / 60); set(Calendar.MINUTE, minute % 60)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (!after(now)) add(Calendar.DAY_OF_MONTH, 1)
        }.timeInMillis
    }

    private fun alarmIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx, 8, Intent(ctx, WakeWindowReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Получатель сообщил время следующей синхронизации (0 — у него её нет). */
    fun onPeerSchedule(ctx: Context, nextAt: Long) {
        val m = if (nextAt <= 0) Prefs.PEER_NO_SCHEDULE
        else Calendar.getInstance().apply { timeInMillis = nextAt }.let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
        if (m == Prefs.peerSyncMinute(ctx)) return
        Prefs.setPeerSyncMinute(ctx, m)
        apply(ctx)
    }

    /** Включить/выключить ожидание по настройке и окну; будильник на следующую границу окна. */
    fun apply(ctx: Context) {
        val am = ctx.getSystemService(android.app.AlarmManager::class.java)
        am?.cancel(alarmIntent(ctx))
        if (!Prefs.wakeListen(ctx) || Prefs.mode(ctx) != Prefs.MODE_SOURCE) { stopListening(ctx); return }
        val w = window(ctx) ?: run { listen(ctx); return }
        val inside = inWindow(w, nowMinute())
        if (inside) listen(ctx) else {
            stopListening(ctx)
            logOnce(ctx, str(R.string.log_listen_pause, AutoSync.timeLabel(w.first),
                AutoSync.timeLabel(Prefs.peerSyncMinute(ctx))))
        }
        // Неточный будильник: Android может сдвинуть его на несколько минут, запас окна это покрывает
        runCatching {
            am?.setAndAllowWhileIdle(android.app.AlarmManager.RTC_WAKEUP,
                nextAt(if (inside) w.second else w.first), alarmIntent(ctx))
        }
    }

    @Volatile private var lastWake = 0L
    /** Чужую подпись пишем в журнал не чаще раза в 10 минут. */
    @Volatile private var lastBadLog = -10 * 60_000L

    /** Пришёл сигнал: проверяем подпись и включаем раздачу. */
    fun onSignal(ctx: Context, results: List<ScanResult>) {
        val password = Prefs.sourcePassword(ctx)
        if (results.none { verify(password, it.scanRecord?.getServiceData(SERVICE)) }) {
            // Сигнал пришёл, но подпись не та: на получателе сохранён другой пароль раздачи
            val t = SystemClock.elapsedRealtime()
            if (t - lastBadLog > 10 * 60_000) { lastBadLog = t; AppLog.add(ctx, str(R.string.log_wake_bad_sig)) }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastWake < 60_000 || SourceService.serving.value != null) return
        lastWake = now
        AppLog.add(ctx, str(R.string.log_wake_received))
        runCatching { SourceService.start(ctx) }
            .onFailure { AppLog.add(ctx, str(R.string.log_serve_failed, it.message ?: "")) }
    }
}

/** Будильник на начало и конец окна ожидания. */
class WakeWindowReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) = WakeBle.apply(ctx)
}

/** Сюда система присылает найденные Bluetooth-сигналы, даже если приложение закрыто. */
class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        @Suppress("DEPRECATION")
        val list: List<ScanResult> = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableArrayListExtra(android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT, ScanResult::class.java).orEmpty()
        else intent.getParcelableArrayListExtra<ScanResult>(android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT).orEmpty()
        if (list.isNotEmpty()) WakeBle.onSignal(ctx, list)
    }
}
