package com.lighttv.launcher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * Starts the persistent iPhone remote after a cold TV boot or app update.
 * The pairing token and port remain unchanged, so the existing iPhone shortcut is preserved.
 */
class RadikControlBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        // Configure ZRAM independently; the manager never resizes an active swap device.
        RadikZramManager.configureAtBoot()

        val serviceIntent = Intent(context, RadikControlService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(serviceIntent)
            } else {
                context.startService(serviceIntent)
            }
            Log.i("RadikControl", "Control service start requested after $action")
        } catch (e: Exception) {
            Log.e("RadikControl", "Remote service could not start after $action", e)
        }
    }
}
