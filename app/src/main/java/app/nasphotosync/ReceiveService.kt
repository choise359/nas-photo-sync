package app.nasphotosync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import fi.iki.elonen.NanoHTTPD

/**
 * Приём файлов: держит сервер и объявляет устройство в сети.
 * На телевизоре работает всегда (запуск при включении ТВ), на телефоне — по кнопке
 * и выключается сам, если [PHONE_IDLE_MIN] минут ничего не приходило.
 */
class ReceiveService : Service() {

    companion object {
        private const val CHANNEL = "receive"
        private const val NOTIF_ID = 3
        private const val ACTION_STOP = "app.nasphotosync.STOP_RECEIVE"

        /** Телефон: выключить приём, если столько минут ничего не приходило. */
        const val PHONE_IDLE_MIN = 10

        /** Запущен ли приём сейчас (для экрана телефона). */
        val running get() = ReceiveState.listening.value != null

        fun start(ctx: Context) {
            if (BuildConfig.IS_TV && !Prefs.receiveEnabled(ctx)) return
            SecurityAlert.clear(ctx, SecurityAlert.RECEIVE)
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ReceiveService::class.java)) }
                .onFailure { AppLog.add(ctx, str(R.string.log_serve_failed, it.message ?: "")) }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ReceiveService::class.java))
        }

        /** Имя устройства, как его видно в сети. */
        fun deviceName(ctx: Context): String =
            Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
                ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    private var server: ReceiveServer? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Телефон: раз в 30 секунд проверяем, не пора ли выключить приём. */
    private val idleCheck = object : Runnable {
        override fun run() {
            val idle = android.os.SystemClock.elapsedRealtime() - ReceiveState.lastActivity()
            if (ReceiveState.transfer.value == null && idle > PHONE_IDLE_MIN * 60_000L) {
                AppLog.add(this@ReceiveService, str(R.string.log_rx_autostop, PHONE_IDLE_MIN))
                stopSelf()
            } else handler.postDelayed(this, 30_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Кнопка «Выключить приём» в уведомлении
        if (intent?.action == ACTION_STOP) {
            if (BuildConfig.IS_TV) Prefs.setReceiveEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        val type = when {
            // specialUse объявлен только в ТВ-сборке; телефону хватает dataSync (приём недолгий)
            BuildConfig.IS_TV && Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification(str(R.string.notif_starting)), type)
        if (server == null) {
            val name = deviceName(this)
            try {
                server = ReceiveServer(applicationContext, Discovery.PORT_RX, name) { ip ->
                    handler.post {
                        Prefs.setReceiveEnabled(this, false)
                        Prefs.newReceiveCode(this)
                        SecurityAlert.raise(this, SecurityAlert.RECEIVE, ip, screenIntent())
                    }
                    // Даём уйти ответу «слишком много неверных кодов» и выключаемся
                    handler.postDelayed({ stopSelf() }, 700)
                }.also { it.start(30_000, false) }
            } catch (e: Exception) {
                AppLog.add(this, str(R.string.log_serve_failed, e.message ?: ""))
                stopSelf()
                return START_NOT_STICKY
            }
            registerNsd(name)
            @Suppress("DEPRECATION")
            wifiLock = getSystemService(WifiManager::class.java)
                ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SyncFile:rx")?.also { it.acquire() }
            val address = "${Discovery.localIp(this) ?: "?"}:${Discovery.PORT_RX}"
            ReceiveState.listening.postValue(address)
            AppLog.add(this, str(R.string.log_rx_on, address))
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, notification(str(R.string.notif_receive_ready, address)))
        }
        if (!BuildConfig.IS_TV) {
            ReceiveState.touch()
            handler.removeCallbacks(idleCheck)
            handler.postDelayed(idleCheck, 30_000)
        }
        // На ТВ служба поднимется снова сама, если систему пришлось освободить память.
        return if (BuildConfig.IS_TV) START_STICKY else START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        runCatching { server?.stop() }
        server = null
        nsdListener?.let { l -> runCatching { getSystemService(NsdManager::class.java).unregisterService(l) } }
        nsdListener = null
        runCatching { wifiLock?.release() }
        ReceiveState.listening.postValue(null)
        AppLog.add(this, str(R.string.log_rx_off))
        super.onDestroy()
    }

    private fun registerNsd(name: String) {
        val info = NsdServiceInfo().apply {
            serviceName = name
            serviceType = Discovery.TYPE_RX
            port = Discovery.PORT_RX
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {}
            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                AppLog.add(this@ReceiveService, str(R.string.log_nsd_failed, errorCode))
            }
            override fun onServiceUnregistered(si: NsdServiceInfo) {}
            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
        }
        runCatching {
            getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            nsdListener = l
        }
    }

    private fun screenIntent(): Intent =
        if (BuildConfig.IS_TV) packageManager.getLaunchIntentForPackage(packageName) ?: Intent()
        else Intent().setClassName(this, ReceiveService::class.java.name.substringBeforeLast('.') + ".ReceiveActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.channel_receive), NotificationManager.IMPORTANCE_LOW))
        // Нажатие открывает экран приёма (на телефоне — «Приём файлов», на ТВ — главный экран)
        val open = PendingIntent.getActivity(this, 0, screenIntent(), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ReceiveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(str(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, str(R.string.rx_off), stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
