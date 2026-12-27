package com.manish.dost

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** v5.1 alarm fallback: if vivo/Android killed the listening service
 *  (screen off, swipe-away, battery saver), this alarm wakes the app
 *  and restarts listening by itself — no app open, no circle tap. */
class RestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        AssistantService.ensureAlwaysOn(context)
        AssistantService.scheduleKeeper(context)
    }
}
