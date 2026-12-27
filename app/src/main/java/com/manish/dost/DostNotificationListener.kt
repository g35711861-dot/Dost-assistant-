package com.manish.dost

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Stores the latest notification text so "notification पढ़ो" can read it.
 *  User must enable Dost in Settings > Notification access. */
class DostNotificationListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val extras = sbn?.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString().orEmpty()
        if (title.isNotBlank() || text.isNotBlank()) {
            latest = listOf(title, text).filter { it.isNotBlank() }.joinToString(": ")
        }
    }

    companion object {
        @Volatile var latest: String? = null
    }
}
