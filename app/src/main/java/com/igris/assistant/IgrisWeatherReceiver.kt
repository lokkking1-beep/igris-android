package com.igris.assistant

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar

class IgrisWeatherReceiver : BroadcastReceiver() {

    companion object {
        const val CHANNEL_ID = "igris_morning_weather"
        const val ACTION_WEATHER = "com.igris.assistant.MORNING_WEATHER"
        private const val PREFS = "igris_weather_prefs"

        val CITIES = mapOf(
            "Nashik" to Pair(19.9975, 73.7898),
            "Pune" to Pair(18.5204, 73.8567),
            "Mumbai" to Pair(19.0760, 72.8777),
            "Delhi" to Pair(28.6139, 77.2090),
            "Bengaluru" to Pair(12.9716, 77.5946),
            "Nagpur" to Pair(21.1458, 79.0882),
            "Hyderabad" to Pair(17.3850, 78.4867),
            "Jaipur" to Pair(26.9124, 75.7873),
            "Ahmedabad" to Pair(23.0225, 72.5714),
            "Surat" to Pair(21.1702, 72.8311),
            "Thane" to Pair(19.2183, 72.9781),
            "Kolhapur" to Pair(16.7050, 74.2433)
        )

        private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun getConfigJson(ctx: Context): String {
            val p = prefs(ctx)
            return JSONObject().apply {
                put("enabled", p.getBoolean("enabled", true))
                put("hour", p.getInt("hour", 7))
                put("minute", p.getInt("minute", 30))
                put("city", p.getString("city", "Nashik") ?: "Nashik")
            }.toString()
        }

        fun saveAndApply(ctx: Context, enabled: Boolean, hour: Int, minute: Int, city: String): String {
            val validCity = if (city in CITIES) city else "Nashik"
            val h = hour.coerceIn(0, 23)
            val m = minute.coerceIn(0, 59)
            prefs(ctx).edit()
                .putBoolean("enabled", enabled)
                .putInt("hour", h)
                .putInt("minute", m)
                .putString("city", validCity)
                .apply()
            if (enabled) scheduleMorningAlert(ctx, h, m) else cancelAlert(ctx)
            val hh = h.toString().padStart(2, '0')
            val mm = m.toString().padStart(2, '0')
            return if (enabled) "Weather alert set: $validCity at $hh:$mm" else "Weather alert turned OFF"
        }

        fun scheduleFromPrefs(ctx: Context) {
            val p = prefs(ctx)
            if (p.getBoolean("enabled", true)) {
                scheduleMorningAlert(ctx, p.getInt("hour", 7), p.getInt("minute", 30))
            } else {
                cancelAlert(ctx)
            }
        }

        fun scheduleMorningAlert(ctx: Context, hour: Int = 7, minute: Int = 30) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(ctx, IgrisWeatherReceiver::class.java).apply { action = ACTION_WEATHER }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx, 8801, intent, flags)
            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
            }
            am.setInexactRepeating(AlarmManager.RTC_WAKEUP, cal.timeInMillis, AlarmManager.INTERVAL_DAY, pi)
        }

        fun cancelAlert(ctx: Context) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(ctx, IgrisWeatherReceiver::class.java).apply { action = ACTION_WEATHER }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
            val pi = PendingIntent.getBroadcast(ctx, 8801, intent, flags)
            am.cancel(pi)
        }

        fun triggerTestNow(ctx: Context) {
            val intent = Intent(ctx, IgrisWeatherReceiver::class.java).apply { action = ACTION_WEATHER }
            ctx.sendBroadcast(intent)
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            scheduleFromPrefs(context)
            return
        }
        val pending = goAsync()
        Thread {
            val city = prefs(context).getString("city", "Nashik") ?: "Nashik"
            val coords = CITIES[city] ?: Pair(19.9975, 73.7898)
            try {
                val url = URL("https://api.open-meteo.com/v1/forecast?latitude=${coords.first}&longitude=${coords.second}&current=temperature_2m,relative_humidity_2m,wind_speed_10m&timezone=auto")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8000
                    readTimeout = 8000
                }
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                conn.disconnect()
                val cur = JSONObject(body).getJSONObject("current")
                val temp = cur.optDouble("temperature_2m", 0.0)
                val hum = cur.optInt("relative_humidity_2m", 0)
                val wind = cur.optDouble("wind_speed_10m", 0.0)
                showNotif(context, "$city · ${temp}°C", "Humidity: $hum% | Wind: $wind km/h")
            } catch (_: Exception) {
                showNotif(context, "$city Weather", "Weather fetch abhi offline hai.")
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun showNotif(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Igris Morning Weather", NotificationManager.IMPORTANCE_DEFAULT)
            nm.createNotificationChannel(ch)
        }
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        nm.notify(8801, n)
    }
}
