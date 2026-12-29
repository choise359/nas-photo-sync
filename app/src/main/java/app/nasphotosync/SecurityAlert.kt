package app.nasphotosync

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.app.NotificationCompat

/**
 * Предупреждение «код 3 раза введён неверно, приём выключен».
 * Хранится, пока приём не включат снова вручную, и показывается уведомлением и на экране.
 */
object SecurityAlert {
    const val RECEIVE = "rx"
    const val SOURCE = "src"
    private const val CHANNEL = "alerts"

    private fun p(ctx: Context) = ctx.getSharedPreferences("alerts", Context.MODE_PRIVATE)
    private fun notifId(kind: String) = if (kind == RECEIVE) 11 else 12

    /** Текст предупреждения или null, если всё в порядке. */
    fun text(ctx: Context, kind: String): String? {
        val ip = p(ctx).getString(kind, null) ?: return null
        return str(if (kind == RECEIVE) R.string.alert_rx_text else R.string.alert_src_text, ip)
    }

    fun clear(ctx: Context, kind: String) {
        if (!p(ctx).contains(kind)) return
        p(ctx).edit().remove(kind).apply()
        ctx.getSystemService(NotificationManager::class.java).cancel(notifId(kind))
    }

    /** Вызывать в главном потоке. */
    fun raise(ctx: Context, kind: String, ip: String, open: Intent) {
        p(ctx).edit().putString(kind, ip).commit()
        val title = str(if (kind == RECEIVE) R.string.alert_rx_title else R.string.alert_src_title)
        val text = text(ctx, kind) ?: return
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, str(R.string.channel_alerts), NotificationManager.IMPORTANCE_HIGH))
        val pi = PendingIntent.getActivity(ctx, notifId(kind), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        runCatching {
            nm.notify(
                notifId(kind),
                NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build(),
            )
        }
        // На телевизоре уведомления почти не видны, поэтому показываем ещё и поверх экрана
        if (BuildConfig.IS_TV) runCatching { Toast.makeText(ctx, "SyncFile: $title", Toast.LENGTH_LONG).show() }
    }
}
