package com.igris.assistant

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.CopyOnWriteArrayList

class IgrisNotifListener : NotificationListenerService() {
    companion object {
        private val recent = CopyOnWriteArrayList<String>()

        fun hasAccess(ctx: Context): Boolean {
            val flat = Settings.Secure.getString(ctx.contentResolver, "enabled_notification_listeners") ?: return false
            val cn = ComponentName(ctx, IgrisNotifListener::class.java).flattenToString()
            return flat.contains(cn) || flat.contains(ctx.packageName)
        }

        fun getSummary(limit: Int = 3): List<String> {
            return recent.takeLast(limit).reversed()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.isOngoing) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val appName = try {
            val ai = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            pkg.substringAfterLast(".")
        }
        val cleanText = if (text.length > 90) text.take(90) + "..." else text
        val entry = if (title.isNotBlank() && cleanText.isNotBlank()) "$appName: $title — $cleanText"
                    else "$appName: ${title.ifBlank { cleanText }}"
        recent.removeAll { it == entry }
        recent.add(entry)
        while (recent.size > 10) recent.removeAt(0)
    }
}
