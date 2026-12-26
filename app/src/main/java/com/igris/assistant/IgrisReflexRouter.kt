package com.igris.assistant

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object IgrisReflexRouter {

    // Hardcoded Bank / UPI / Wallet blocklist (never auto-tap or dump UI!)
    val BLOCKED_PACKAGES = setOf(
        "com.phonepe.app",
        "com.google.android.apps.nbu.paisaclient",
        "net.one97.paytm",
        "in.org.npci.upiapp",
        "com.sbi.lotusintouch",
        "com.sbi.upi",
        "com.snapwork.hdfc",
        "com.csam.icici.bank.imobile",
        "com.axis.mobile",
        "com.msf.kbank.mobile",
        "com.dreamplug.androidapp",
        "com.freecharge.android",
        "com.mobikwik_new",
        "com.bankofbaroda.mconnect",
        "com.pnb.one"
    )

    fun isBlockedPackage(pkgName: String?): Boolean {
        if (pkgName.isNullOrBlank()) return false
        val p = pkgName.lowercase(Locale.ROOT)
        if (p in BLOCKED_PACKAGES) return true
        return p.contains("upi") || p.contains("bank") || p.contains("paytm") || p.contains("phonepe")
    }

    fun vibrate(ctx: Context, ms: Long = 45L) {
        try {
            val v = ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(ms)
            }
        } catch (_: Exception) {}
    }

    fun needsConfirmation(text: String): Boolean {
        val t = text.lowercase(Locale.ROOT)
        return listOf("send", "bhej", "call ", "phone lagao", "delete", "uninstall", "pay ", "transfer").any { t.contains(it) }
    }

    // Returns instant spoken/displayed reply if handled locally (<0.3s), else null (send to LLM)
    fun tryHandle(ctx: Context, raw: String): String? {
        val q = raw.lowercase(Locale.ROOT).trim()
        if (q.isEmpty()) return null

        // Battery check
        if (q.contains("battery") || q.contains("बैटरी") || q.contains("charge")) {
            val bm = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = bm?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = bm?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = bm?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1
            vibrate(ctx, 35L)
            return if (pct >= 0) "Battery $pct% hai${if (charging) " (charging)" else ""}." else "Battery status read nahi hua."
        }

        // Time / Date
        if (q == "time" || q.contains("kitna baje") || q.contains("what time") || q.contains("samay")) {
            val now = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
            vibrate(ctx, 30L)
            return "Abhi $now ho raha hai."
        }
        if (q.contains("date") || q.contains("aaj ki tarikh") || q.contains("what day")) {
            val today = SimpleDateFormat("EEEE, d MMMM yyyy", Locale.getDefault()).format(Date())
            vibrate(ctx, 30L)
            return "Aaj $today hai."
        }

        // Torch ON / OFF
        if (q.contains("torch") || q.contains("flashlight") || q.contains("टॉर्च")) {
            val turnOn = !(q.contains("off") || q.contains("band") || q.contains("बंद"))
            return setTorch(ctx, turnOn)
        }

        // Volume controls
        if (q.contains("volume") || q.contains("awaaz") || q.contains("awaz")) {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return when {
                q.contains("mute") || q.contains("band") || q.contains("zero") -> {
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                    "Volume mute kar diya."
                }
                q.contains("full") || q.contains("max") -> {
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, max, AudioManager.FLAG_SHOW_UI)
                    "Volume full kar diya."
                }
                q.contains("up") || q.contains("badha") || q.contains("zyada") -> {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                    "Volume badha diya."
                }
                q.contains("down") || q.contains("kam") || q.contains("slow") -> {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                    "Volume kam kar diya."
                }
                else -> null
            }
        }

        // Wi-Fi / Bluetooth settings
        if (q.contains("wifi") || q.contains("wi-fi")) {
            openIntent(ctx, Intent(Settings.ACTION_WIFI_SETTINGS))
            return "Wi-Fi settings khol raha hoon."
        }
        if (q.contains("bluetooth")) {
            openIntent(ctx, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            return "Bluetooth settings khol raha hoon."
        }

        // Maps -> Uber / Rapido Ride Helper
        if (q.contains("uber") || q.contains("rapido")) {
            val rideApp = if (q.contains("rapido")) "rapido" else "uber"
            val dest = IgrisAccessibilityService.instance?.getCurrentMapsDestination()
                ?: q.replace(Regex(".*?(to|for|ke liye)\\s+"), "").trim()
            return openRideApp(ctx, dest, rideApp)
        }

        // Quick app open
        val apps = mapOf(
            "youtube" to "com.google.android.youtube",
            "whatsapp" to "com.whatsapp",
            "यूट्यूब" to "com.google.android.youtube",
            "युटुब" to "com.google.android.youtube",
            "यू ट्यूब" to "com.google.android.youtube",
            "व्हाट्सएप" to "com.whatsapp",
            "व्हाट्सऐप" to "com.whatsapp",
            "इंस्टाग्राम" to "com.instagram.android",
            "टेलीग्राम" to "org.telegram.messenger",
            "गूगल" to "com.google.android.googlequicksearchbox",
            "मैप्स" to "com.google.android.apps.maps",
            "स्पॉटिफाई" to "com.spotify.music",
            "कैमरा" to "com.android.camera",
            "सेटिंग्स" to "com.android.settings",
            "सेटिंग" to "com.android.settings",
            "instagram" to "com.instagram.android",
            "maps" to "com.google.android.apps.maps",
            "chess" to "com.chess",
            "chrome" to "com.android.chrome",
            "settings" to "com.android.settings"
        )
        val isOpenCmd = q.startsWith("open ") || q.contains(" kholo") ||
            q.contains("laga do") || q.contains("lagao") || q.contains("chala do") ||
            q.contains("chalao") || q.contains("chalu karo") || q.contains("open karo") ||
            q.contains("लगा दो") || q.contains("लगाओ") || q.contains("खोलो") ||
            q.contains("खोल दो") || q.contains("चलाओ") || q.contains("चला दो") ||
            q.contains("चालू करो") || q.contains("ओपन") || q.contains("स्टार्ट") || q.contains("खोल") || q.contains("चला") || q.contains("लगा") || q.contains("ओपन करो") || q.contains("स्टार्ट करो") || q.contains("start karo")
        if (isOpenCmd) {
            for ((name, pkgName) in apps) {
                if (q.contains(name)) {
                    val launch = ctx.packageManager.getLaunchIntentForPackage(pkgName)
                    if (launch != null) {
                        openIntent(ctx, launch)
                        vibrate(ctx, 40L)
                        return "$name khol raha hoon."
                    }
                }
            }
        }

        return null
    }

    private fun setTorch(ctx: Context, on: Boolean): String {
        return try {
            val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull() ?: return "Flashlight nahi mila."
            cm.setTorchMode(id, on)
            vibrate(ctx, 40L)
            if (on) "Torch on kar diya." else "Torch off kar diya."
        } catch (_: Exception) {
            "Torch toggle nahi ho paya."
        }
    }

    fun openRideApp(ctx: Context, destination: String, provider: String = "uber"): String {
        val enc = Uri.encode(destination.ifBlank { "Nashik" })
        val uri = if (provider == "rapido") {
            Uri.parse("rapido://booking?drop=$enc")
        } else {
            Uri.parse("uber://?action=setPickup&pickup=my_location&dropoff[formatted_address]=$enc")
        }
        return try {
            val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            vibrate(ctx, 50L)
            "$provider mein '$destination' khol raha hoon."
        } catch (_: Exception) {
            "$provider app installed nahi hai ya link open nahi hua."
        }
    }

    private fun openIntent(ctx: Context, intent: Intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
        } catch (_: Exception) {}
    }
}
