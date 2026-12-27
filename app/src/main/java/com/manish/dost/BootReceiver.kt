package com.manish.dost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/** v3.9: wake listening auto-starts — Manish must never have to open the
 *  app and tap the centre circle. Starts on phone boot and after the app
 *  is updated. (vivo battery/background restrictions can still delay it;
 *  default-assistant + battery unrestricted is the strongest setting.) */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_USER_PRESENT) return
        try {
            val svc = Intent(context, AssistantService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(svc)
            else context.startService(svc)
        } catch (e: Exception) {}
    }
}
