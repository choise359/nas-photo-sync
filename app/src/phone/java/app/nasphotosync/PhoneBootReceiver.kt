package app.nasphotosync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** После перезагрузки телефона или обновления приложения: снова ждём Bluetooth-сигнал, ставим расписание. */
class PhoneBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                WakeBle.apply(ctx)
                AutoSync.apply(ctx)
            }
        }
    }
}
