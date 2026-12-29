package app.nasphotosync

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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import fi.iki.elonen.NanoHTTPD

/** Режим «Источник»: держит HTTP-сервер и объявляет телефон в сети, пока включена раздача. */
class SourceService : Service() {

    companion object {
        const val PORT = 8765
        /** Выключить раздачу, если никто не подключился за это время. */
        const val IDLE_NO_CLIENT_MIN = 10
        /** Выключить раздачу через столько минут после окончания сессии. */
        const val IDLE_AFTER_SESSION_MIN = 5
        /** Получатель проверил, что нового, но ещё не начал копировать: ждём дольше. */
        const val IDLE_AFTER_PREVIEW_MIN = 30
        private const val CHANNEL = "serve"
        private const val NOTIF_ID = 2
        private const val ACTION_STOP = "stop"

        /** Адрес раздачи, если она включена; null — выключена. */
        val serving = MutableLiveData<String?>(null)

        fun start(ctx: Context) {
            SecurityAlert.clear(ctx, SecurityAlert.SOURCE)
            ContextCompat.startForegroundService(ctx, Intent(ctx, SourceService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, SourceService::class.java))
        }
    }

    private var server: PhotoServer? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var startedAt = 0L
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Раз в 30 секунд проверяем, не пора ли выключить раздачу. */
    private val idleCheck = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            val (lastList, lastFile) = SessionTracker.lastListAndFile()
            val min = 60_000L
            when {
                lastList == 0L && lastFile == 0L && now - startedAt > IDLE_NO_CLIENT_MIN * min -> {
                    AppLog.add(this@SourceService, str(R.string.log_autostop_idle, IDLE_NO_CLIENT_MIN))
                    stopSelf()
                }
                // Была проверка, а копирование после неё не начиналось
                lastList > lastFile && now - lastList > IDLE_AFTER_PREVIEW_MIN * min -> {
                    AppLog.add(this@SourceService, str(R.string.log_autostop_preview, IDLE_AFTER_PREVIEW_MIN))
                    stopSelf()
                }
                lastFile != 0L && lastFile >= lastList && now - lastFile > IDLE_AFTER_SESSION_MIN * min -> {
                    AppLog.add(this@SourceService, str(R.string.log_autostop_done, IDLE_AFTER_SESSION_MIN))
                    stopSelf()
                }
                else -> handler.postDelayed(this, 30_000)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIF_ID, notification(str(R.string.notif_starting)), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

        if (server == null) {
            try {
                server = PhotoServer(applicationContext, PORT) { ip ->
                    handler.post {
                        Prefs.newSourcePassword(this)
                        SecurityAlert.raise(this, SecurityAlert.SOURCE, ip, Intent(this, MainActivity::class.java))
                    }
                    handler.postDelayed({ stopSelf() }, 700)
                }.also {
                    it.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                }
            } catch (e: Exception) {
                AppLog.add(this, str(R.string.log_serve_failed, e.message ?: ""))
                stopSelf()
                return START_NOT_STICKY
            }
            SessionTracker.clear()
            startedAt = android.os.SystemClock.elapsedRealtime()
            handler.postDelayed(idleCheck, 30_000)
            registerNsd()
            acquireLocks()
            val address = "${Discovery.localIp(this) ?: "?"}:$PORT"
            serving.postValue(address)
            AppLog.add(this, str(R.string.log_serve_on, address))
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_ID, notification(str(R.string.notif_serving, address)))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(idleCheck)
        runCatching { server?.stop() }
        server = null
        nsdListener?.let { l ->
            runCatching { getSystemService(NsdManager::class.java).unregisterService(l) }
        }
        nsdListener = null
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
        serving.postValue(null)
        AppLog.add(this, str(R.string.log_serve_off))
        super.onDestroy()
    }

    private fun registerNsd() {
        val info = NsdServiceInfo().apply {
            serviceName = "SyncFile ${Build.MODEL}"
            serviceType = Discovery.TYPE
            port = PORT
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(si: NsdServiceInfo) {}
            override fun onRegistrationFailed(si: NsdServiceInfo, errorCode: Int) {
                AppLog.add(this@SourceService, str(R.string.log_nsd_failed, errorCode))
            }
            override fun onServiceUnregistered(si: NsdServiceInfo) {}
            override fun onUnregistrationFailed(si: NsdServiceInfo, errorCode: Int) {}
        }
        runCatching {
            getSystemService(NsdManager::class.java).registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
            nsdListener = l
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        // Чтобы телефон не засыпал и не отключал Wi‑Fi, пока идёт копирование.
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nasphotosync:serve")
            .apply { acquire(4 * 60 * 60 * 1000L) }
        wifiLock = (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "nasphotosync:serve")
            .apply { acquire() }
    }

    private fun notification(text: String): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, str(R.string.channel_serve), NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, SourceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(str(R.string.notif_serve_title))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, str(R.string.action_stop), stop)
            .build()
    }
}
