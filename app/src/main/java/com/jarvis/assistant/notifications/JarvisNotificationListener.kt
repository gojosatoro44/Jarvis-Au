package com.jarvis.assistant.notifications

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.CopyOnWriteArrayList

data class CapturedNotification(
    val appName: String,
    val title: String,
    val message: String,
    val timestamp: Long
)

class JarvisNotificationListener : NotificationListenerService() {

    companion object {
        val recentNotifications = CopyOnWriteArrayList<CapturedNotification>()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        if ((notification.flags and Notification.FLAG_ONGOING_EVENT) != 0) return

        val extras = notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val pkg = sbn.packageName ?: ""
        val friendlyApp = pkg.substringAfterLast(".").replaceFirstChar { it.uppercase() }

        recentNotifications.add(
            0,
            CapturedNotification(
                appName = friendlyApp,
                title = title,
                message = text,
                timestamp = sbn.postTime
            )
        )
        while (recentNotifications.size > 25) {
            recentNotifications.removeAt(recentNotifications.lastIndex)
        }
    }
}
