package app.nasphotosync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Включает приём при старте телевизора и после обновления приложения. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (!ctx.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)) return
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON" -> ReceiveService.start(ctx)
        }
    }
}
