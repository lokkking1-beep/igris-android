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

        private val SENSITIVE_KEYWORDS = listOf(
            "otp", "one time", "one-time", "verification code", "verification",
            "passcode", "password", "passwd", "security code", "login code",
            "mpin", "upi pin", "atm pin", "cvv", "cvc", "pin:", "pin ",
            "debited", "credited", "debit card", "credit card", "debit",
            "upi ref", "upi id", "bank txn", "net banking", "account balance",
            "txn alert", "2fa"
        )
        private val SENSITIVE_WORD_RE = Regex("\\b(pin|cvv|cvc|upi|otp|mpin)\\b", RegexOption.IGNORE_CASE)
        private val SENSITIVE_CODE_RE = Regex("\\b(pin|otp|code|cvv|mpin)\\b[^\\d]{0,12}\\d{3,8}", RegexOption.IGNORE_CASE)

        fun isSensitiveNotification(title: String, text: String, subText: String = ""): Boolean {
            val low = "$title $text $subText".lowercase(java.util.Locale.ROOT)
            if (SENSITIVE_KEYWORDS.any { low.contains(it) }) return true
            if (SENSITIVE_WORD_RE.containsMatchIn(low)) return true
            if (SENSITIVE_CODE_RE.containsMatchIn(low)) return true
            return false
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence("android.title")?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence("android.text")?.toString()?.trim().orEmpty()
        val subText = extras.getCharSequence("android.subText")?.toString()?.trim().orEmpty()
        if (pkg == IgrisCallAnnouncer.TRUECALLER_PKG) {
            IgrisCallAnnouncer.onTruecallerNotification(pkg, title, text, subText)
        }
        if (sbn.isOngoing) return
        if (pkg == packageName || pkg == "android" || pkg == "com.android.systemui") return
        if (title.isBlank() && text.isBlank()) return
        // Block sensitive OTP / PIN / CVV / bank / UPI / password notifications before mirroring or storing
        if (isSensitiveNotification(title, text, subText)) return
        if (pkg == "com.whatsapp" || pkg == "com.whatsapp.w4b") {
            val isGroup = IgrisPcBridge.isGroupWhatsAppNotification(
                title,
                extras.getBoolean("android.isGroupConversation", false),
                extras.getCharSequence("android.conversationTitle")?.toString()
            )
            val tsNow = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
            IgrisPcBridge.mirrorPhoneNotifAsync(applicationContext, pkg, title, text, isGroup, tsNow)
        }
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
