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
        // Default: Nashik, Maharashtra
        const val DEFAULT_LAT = 19.9975
        const val DEFAULT_LON = 73.7898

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
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val pending = goAsync()
        Thread {
            try {
                val url = URL("https://api.open-meteo.com/v1/forecast?latitude=$DEFAULT_LAT&longitude=$DEFAULT_LON&current=temperature_2m,relative_humidity_2m,wind_speed_10m&timezone=auto")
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
                showNotif(context, "Good Morning · ${temp}°C", "Humidity: $hum% | Wind: $wind km/h")
            } catch (_: Exception) {
                showNotif(context, "IGRIS Weather", "Weather fetch abhi offline hai.")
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
