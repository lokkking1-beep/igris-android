package com.igris.assistant

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class OpenJarvisCore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("igris_openjarvis_core", Context.MODE_PRIVATE)
    private val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale("en", "IN"))

    fun getDeviceTelemetry(): JSONObject {
        val obj = JSONObject()
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            obj.put("battery_pct", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            obj.put("is_charging", bm.isCharging)
        } catch (_: Exception) { obj.put("battery_pct", -1) }
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            obj.put("ram_free_mb", mi.availMem / (1024 * 1024))
            obj.put("ram_total_mb", mi.totalMem / (1024 * 1024))
            obj.put("low_memory", mi.lowMemory)
        } catch (_: Exception) {}
        obj.put("online", isOnline())
        obj.put("timestamp", fmt.format(Date()))
        return obj
    }

    private fun isOnline(): Boolean {
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            false
        }
    }

    fun classifyAgent(command: String): String {
        val q = command.lowercase(Locale.ROOT).trim()
        return when {
            Regex("\\b(call|dial|phone|whatsapp|sms|message|msg|text|open|launch|torch|flashlight|volume|brightness|wifi|bluetooth|tap|home|back|कॉल|फोन|मैसेज)\\b").containsMatchIn(q) -> "phone"
            Regex("\\b(alarm|timer|remind|schedule|task|brief|digest|routine)\\b").containsMatchIn(q) -> "scheduler"
            Regex("\\b(yaad|yad|remember|memory|save|note|knowledge|kya sikha)\\b").containsMatchIn(q) -> "memory"
            Regex("\\b(what|who|why|how|explain|wiki|search|google|weather|kya hota|bare me|jankari)\\b").containsMatchIn(q) -> "research"
            else -> "chat"
        }
    }

    fun rememberFact(key: String, value: String): Boolean {
        val k = key.trim().lowercase(Locale.ROOT)
        if (k.isBlank() || value.isBlank()) return false
        val all = JSONObject(prefs.getString("memory_kv", "{}") ?: "{}")
        all.put(k, JSONObject().apply { put("value", value.trim()); put("saved_at", fmt.format(Date())) })
        prefs.edit().putString("memory_kv", all.toString()).apply()
        return true
    }

    fun recallFact(query: String): String? {
        val q = query.lowercase(Locale.ROOT).trim()
        val all = JSONObject(prefs.getString("memory_kv", "{}") ?: "{}")
        val keys = all.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (q.contains(k) || k.contains(q)) return all.optJSONObject(k)?.optString("value")
        }
        return null
    }

    fun logTrace(command: String, agent: String, ok: Boolean) {
        val arr = JSONArray(prefs.getString("traces", "[]") ?: "[]")
        arr.put(JSONObject().apply { put("cmd", command.take(80)); put("agent", agent); put("ok", ok); put("time", fmt.format(Date())) })
        val trimmed = JSONArray()
        for (i in (arr.length() - 60).coerceAtLeast(0) until arr.length()) trimmed.put(arr.get(i))
        val counts = JSONObject(prefs.getString("agent_counts", "{}") ?: "{}")
        counts.put(agent, counts.optInt(agent, 0) + 1)
        prefs.edit().putString("traces", trimmed.toString()).putString("agent_counts", counts.toString()).apply()
    }

    fun buildMorningBrief(): String {
        val t = getDeviceTelemetry()
        val bat = t.optInt("battery_pct", -1)
        val chg = if (t.optBoolean("is_charging", false)) " (Charging)" else ""
        val ramFree = t.optLong("ram_free_mb", -1)
        val net = if (t.optBoolean("online", false)) "Online" else "Offline"
        val counts = JSONObject(prefs.getString("agent_counts", "{}") ?: "{}")
        var topAgent = "phone"; var topN = 0
        val ck = counts.keys()
        while (ck.hasNext()) { val k = ck.next(); val v = counts.optInt(k, 0); if (v > topN) { topN = v; topAgent = k } }
        val memSize = JSONObject(prefs.getString("memory_kv", "{}") ?: "{}").length()
        return buildString {
            appendLine("OpenJarvis-style Brief (${t.optString("timestamp")})")
            appendLine("• Battery: ${if (bat >= 0) "$bat%$chg" else "N/A"} | RAM Free: ${if (ramFree >= 0) "${ramFree} MB" else "N/A"}")
            appendLine("• Network: $net | Saved Facts: $memSize")
            appendLine("• Most Used Agent: @$topAgent (${topN}x)")
        }.trim()
    }
}
