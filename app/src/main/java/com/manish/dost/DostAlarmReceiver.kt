package com.manish.dost

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.app.Notification

/**
 * दोस्त's own alarm/timer/reminder ring (v4.0 fallback + reminders).
 * Rings the alarm tone, vibrates and posts a full notification with the
 * message, so a timer/reminder actually happens even if the phone's
 * clock app ignored the set-timer intent.
 */
class DostAlarmReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_MESSAGE = "dost_alarm_message"
        private const val CHANNEL = "dost_alarm"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val message = intent.getStringExtra(EXTRA_MESSAGE)
            ?: "दोस्त, समय हो गया"
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 &&
            nm.getNotificationChannel(CHANNEL) == null) {
            val channel = NotificationChannel(CHANNEL, "दोस्त alarm",
                NotificationManager.IMPORTANCE_HIGH).apply {
                description = "दोस्त alarm, timer और reminder"
                setBypassDnd(true)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
        val open = PendingIntent.getActivity(context, 1,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("दोस्त")
            .setContentText(message)
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setCategory(Notification.CATEGORY_ALARM)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setFullScreenIntent(open, true)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { nm.notify((System.currentTimeMillis() % Int.MAX_VALUE).toInt(), notification) }
        catch (e: Exception) {}

        // Ring + vibrate for ~25 seconds.
        val pending = goAsync()
        try {
            val vibrator = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator?.vibrate(VibrationEffect.createWaveform(
                    longArrayOf(0, 600, 400, 600, 400, 600), -1))
            } else {
                @Suppress("DEPRECATION") vibrator?.vibrate(longArrayOf(0, 600, 400, 600), -1)
            }
        } catch (e: Exception) {}
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val ringtone = RingtoneManager.getRingtone(context, uri)
            ringtone?.audioAttributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            ringtone?.play()
            Handler(Looper.getMainLooper()).postDelayed({
                try { ringtone?.stop() } catch (e: Exception) {}
                try { pending.finish() } catch (e: Exception) {}
            }, 25_000)
        } catch (e: Exception) {
            try { pending.finish() } catch (e2: Exception) {}
        }
    }
}
