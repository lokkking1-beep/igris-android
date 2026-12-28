package com.igris.assistant

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class IgrisNotificationListener : NotificationListenerService() {

    companion object {
        private const val MAX_ITEMS = 20
        private val items = ArrayDeque<JSONObject>()

        fun getRecentJson(): String {
            synchronized(items) {
                val arr = JSONArray()
                items.forEach { arr.put(it) }
                return arr.toString()
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || IgrisReflexRouter.isBlockedPackage(pkg)) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()?.trim() ?: ""
        val text = extras.getCharSequence("android.text")?.toString()?.trim() ?: ""
        val subText = extras.getCharSequence("android.subText")?.toString()?.trim() ?: ""
        if (pkg == IgrisCallAnnouncer.TRUECALLER_PKG) {
            IgrisCallAnnouncer.onTruecallerNotification(pkg, title, text, subText)
        }
        if (title.isEmpty() && text.isEmpty()) return

        // Safety: skip OTP / PIN / verification code notifications
        val low = (title + " " + text).lowercase(Locale.ROOT)
        if (listOf("otp", "one time", "verification", "passcode", "cvv", "pin:", "pin ", "debited", "credited", "debit", "credit card", "upi ref", "bank txn").any { low.contains(it) } || Regex("\\b(pin|otp|code)\\b[^\\d]{0,12}\\d{4,8}").containsMatchIn(low)) {
            return
        }

        val tsNow = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") {
            val isGroup = IgrisPcBridge.isGroupWhatsAppNotification(
                title,
                extras.getBoolean("android.isGroupConversation", false),
                extras.getCharSequence("android.conversationTitle")?.toString()
            )
            IgrisPcBridge.mirrorPhoneNotifAsync(applicationContext, pkg, title, text, isGroup, tsNow)
        }
        val entry = JSONObject().apply {
            put("ts", tsNow)
            put("pkg", pkg)
            put("title", title.take(50))
            put("text", text.take(120))
        }
        synchronized(items) {
            if (items.size >= MAX_ITEMS) items.removeFirst()
            items.addLast(entry)
        }
    }
}
