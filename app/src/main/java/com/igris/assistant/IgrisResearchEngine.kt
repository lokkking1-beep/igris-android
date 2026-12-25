package com.igris.assistant

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object IgrisResearchEngine {

    private fun fetchWiki(lang: String, query: String): String? {
        return try {
            val clean = query.trim().replace(" ", "_")
            val url = URL("https://$lang.wikipedia.org/api/rest_v1/page/summary/${Uri.encode(clean)}")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("User-Agent", "IgrisAssistant/1.0")
            }
            if (conn.responseCode != 200) { conn.disconnect(); return null }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val obj = JSONObject(body)
            val title = obj.optString("title", query)
            val extract = obj.optString("extract", "").trim()
            if (extract.length < 20) null else "[$lang Wiki] $title: ${extract.take(360)}"
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchTavily(apiKey: String, query: String): String? {
        if (apiKey.isBlank()) return null
        return try {
            val payload = JSONObject().apply {
                put("api_key", apiKey)
                put("query", query)
                put("search_depth", "basic")
                put("max_results", 3)
            }
            val conn = (URL("https://api.tavily.com/search").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val results = JSONObject(body).optJSONArray("results") ?: return null
            if (results.length() == 0) return null
            val sb = StringBuilder()
            for (i in 0 until minOf(3, results.length())) {
                val r = results.getJSONObject(i)
                sb.append("• ").append(r.optString("title")).append(": ")
                    .append(r.optString("content").take(140)).append("\n")
            }
            sb.toString().trim()
        } catch (_: Exception) {
            null
        }
    }

    fun search(ctx: Context, query: String): String {
        val q = query.trim()
        if (q.length < 2) return "Query bahut chhota hai."
        val tavilyKey = ctx.getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, Context.MODE_PRIVATE)
            .getString("tavily_api_key", "") ?: ""
        fetchTavily(tavilyKey, q)?.let { return it }
        fetchWiki("hi", q)?.let { return it }
        fetchWiki("en", q)?.let { return it }
        return "Live summary nahi mila for: $q"
    }
}
