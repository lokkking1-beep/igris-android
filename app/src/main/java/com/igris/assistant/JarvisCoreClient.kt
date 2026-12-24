package com.igris.assistant

// Ported from Oliv4945/jarvis-android-app (MIT License, Copyright (c) 2019 Oliv')
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object JarvisCoreClient {

    fun baseUrl(rawUrl: String, port: String): String {
        var url = rawUrl.trim().trimEnd('/')
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        val p = port.trim()
        val hostPart = url.substringAfter("://").substringBefore("/")
        return if (p.isEmpty() || hostPart.contains(":")) url else "$url:$p"
    }

    fun ask(rawUrl: String, port: String, key: String, order: String, mute: Boolean): String? {
        val conn = (URL(baseUrl(rawUrl, port) + "/").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 12000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            val body = JSONObject().put("order", order).put("key", key)
            if (mute) body.put("mute", true)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text: String = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IllegalStateException("Core HTTP $code: $text")
            return parseAnswer(text)
        } finally {
            conn.disconnect()
        }
    }

    fun trigger(rawUrl: String, port: String, key: String): String? {
        val enc = java.net.URLEncoder.encode(key, "UTF-8")
        val conn = (URL(baseUrl(rawUrl, port) + "/?action=get_config&key=" + enc).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 8000
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val json = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONObject(json).optString("trigger").ifBlank { null }
        } finally {
            conn.disconnect()
        }
    }

    fun parseAnswer(json: String): String? {
        val arr = try { JSONArray(json) } catch (_: Exception) { return null }
        var answer: String? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            if (obj.has("answer")) {
                answer = obj.optString("answer").ifBlank { null } ?: answer
                continue
            }
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank()) { answer = v; break }
            }
        }
        return answer
    }
}
