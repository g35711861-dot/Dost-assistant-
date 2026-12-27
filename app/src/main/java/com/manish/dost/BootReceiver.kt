package com.manish.dost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** v5.1: listening is ALWAYS ON by itself. Manish must never open the
 *  app or tap the circle to start it — screen off/locked included.
 *  Starts on boot, after app update, and on unlock. If Android/vivo
 *  blocks the foreground-service start from background, an alarm
 *  restart is scheduled as fallback (see AssistantService). */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_USER_PRESENT) return
        AssistantService.ensureAlwaysOn(context)
    }
}
