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
 * Постоянный приём файлов на телевизоре: держит сервер и объявляет ТВ в сети.
 * Запускается при включении ТВ (BootReceiver) и при открытии приложения.
 */
class ReceiveService : Service() {

    companion object {
        private const val CHANNEL = "receive"
        private const val NOTIF_ID = 3

        fun start(ctx: Context) {
            if (!Prefs.receiveEnabled(ctx)) return
            runCatching { ContextCompat.startForegroundService(ctx, Intent(ctx, ReceiveService::class.java)) }
                .onFailure { AppLog.add(ctx, str(R.string.log_serve_failed, it.message ?: "")) }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ReceiveService::class.java))
        }

        /** Имя телевизора, как его видно в сети. */
        fun deviceName(ctx: Context): String =
            Settings.Global.getString(ctx.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
                ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    }

    private var server: ReceiveServer? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = when {
            Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            Build.VERSION.SDK_INT >= 29 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification(str(R.string.notif_starting)), type)
        if (server == null) {
            val name = deviceName(this)
            try {
                server = ReceiveServer(applicationContext, Discovery.PORT_RX, name) {
                    android.os.Handler(mainLooper).post {
                        Prefs.setReceiveEnabled(this, false)
                        stopSelf()
                    }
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
        // Если систему пришлось освободить память, служба поднимется снова сама.
        return START_STICKY
    }

    override fun onDestroy() {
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

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.channel_receive), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, TvActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(str(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
