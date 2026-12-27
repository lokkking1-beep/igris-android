package com.igris.assistant

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object IgrisPcBridge {
    private const val PREF = "igris_pc_bridge"
    private const val KEY_IP = "pc_ip"
    private const val DEFAULT_IP = "192.168.1.9"
    private const val PORT = 8765

    private fun playAckChirp(ok: Boolean) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(if (ok) ToneGenerator.TONE_PROP_ACK else ToneGenerator.TONE_PROP_NACK, 120)
            Thread {
                try { Thread.sleep(220); tg.release() } catch (_: Exception) {}
            }.start()
        } catch (_: Exception) {}
    }

    fun getIp(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return sp.getString(KEY_IP, DEFAULT_IP)?.ifBlank { DEFAULT_IP } ?: DEFAULT_IP
    }

    fun setIp(ctx: Context, ip: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_IP, ip.trim()).apply()
    }

    private fun extractPlayQuery(raw: String): String {
        var q = raw.lowercase()
        q = q.replace(Regex("\\b(igris|pc|laptop|computer|desktop|windows|par|per|pe|mein|me|ka|ki|ke|ko|ek|koi|naya|new|latest|video|videos|gaana|gana|song|songs|music|youtube|yt|laga|lagao|laga do|lagado|chala|chalao|chala do|chalado|baja|bajao|baja do|play|kholo|khol|karo|kardo|kar do|du|do|de|ya|bhai|yaar)\\b"), " ")
        q = q.replace(Regex("\\s+"), " ").trim()
        q = q.replace(Regex("\\bgamer\\s*(seat|feat|feet|sweet|flit|fleet|fit|beat|cheat|street)\\b"), "gamerfleet")
        q = q.replace(Regex("\\b(techno|tekno)\\s*gamers?z?\\b"), "techno gamerz")
        q = q.replace(Regex("\\bcarry\\s*minati\\b"), "carryminati")
        q = q.replace(Regex("\\btotal\\s*gaming\\b"), "total gaming")
        q = q.replace(Regex("\\btriggered\\s*insan\\b"), "triggered insaan")
        return q
    }

    private fun mapToPcCmd(raw: String, norm: String): String {
        val lc = (raw + " " + norm).lowercase()
        val typeM = Regex("(?:pc\\s+)?(?:type|likho)\\s+(.+)").find(raw.trim(), 0)
        if (typeM != null && (lc.contains("pc") || lc.contains("laptop") || lc.contains("computer"))) {
            return "type " + typeM.groupValues[1].trim()
        }
        val wantsMedia = Regex("\\b(play|laga|lagao|lagado|chala|chalao|chalado|baja|bajao|video|gaana|gana|song|music)\\b").containsMatchIn(lc)
        if (wantsMedia) {
            val q = extractPlayQuery(raw)
            val isLat = Regex("\\b(latest|new|naya|recent|aaj)\\b").containsMatchIn(lc)
            if (q.isNotBlank()) return if (isLat) "play latest $q" else "play $q"
        }
        return when {
            lc.contains("lock") || lc.contains("band karo") -> "lock"
            lc.contains("clean") || lc.contains("sort") || lc.contains("saaf") -> "clean downloads"
            lc.contains("download") -> "downloads"
            lc.contains("youtube") -> {
                val q = extractPlayQuery(raw)
                val isLat = Regex("\\b(latest|new|naya|recent|aaj)\\b").containsMatchIn(lc)
                if (q.isNotBlank()) (if (isLat) "play latest $q" else "play $q") else "open youtube"
            }
            lc.contains("chrome") || lc.contains("browser") -> "open chrome"
            lc.contains("screenshot") || lc.contains("shot") -> "screenshot"
            lc.contains("vol up") || lc.contains("volume badhao") || lc.contains("awaz badhao") || lc.contains("sound up") -> "vol up"
            lc.contains("vol down") || lc.contains("volume kam") || lc.contains("awaz kam") || lc.contains("sound down") -> "vol down"
            lc.contains("mute") -> "mute"
            lc.contains("pause") || lc.contains("play") || lc.contains("roko") -> "playpause"
            lc.contains("scroll up") || lc.contains("upar") -> "scroll up"
            lc.contains("scroll") || lc.contains("niche") || lc.contains("neeche") -> "scroll down"
            lc.contains("gold") -> "theme gold"
            lc.contains("cyan") || lc.contains("blue") -> "theme cyan"
            lc.contains("red") || lc.contains("lal") -> "theme red"
            lc.contains("green") || lc.contains("hara") -> "theme green"
            else -> raw.replace(Regex("(?i)\\b(pc|laptop|computer|desktop|par|per|pe|mein|me|karo|kardo|kar do)\\b"), "").trim().ifBlank { "status" }
        }
    }

    private fun postCmd(host: String, pcCmd: String): Pair<Boolean, String> {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("http://$host:$PORT/cmd")
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3500
                readTimeout = 8500
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            val payload = JSONObject().put("cmd", pcCmd).toString()
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).readText()
            if (code in 200..299) {
                val rep = try { JSONObject(body).optString("reply", "Done, boss.") } catch (_: Exception) { "Done, boss." }
                Pair(true, rep)
            } else Pair(false, "PC error $code")
        } catch (e: Exception) {
            Pair(false, e.message ?: "unreachable")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun handleIfPcCommand(
        ctx: Context,
        rawCmd: String,
        normCmd: String,
        onReply: (String) -> Unit
    ): Boolean {
        val lc = (rawCmd + " " + normCmd).lowercase()
        val ipM = Regex("(?:pc|laptop|computer)\\s*ip\\s*([0-9]{1,3}(?:\\.[0-9]{1,3}){3})").find(lc)
        if (ipM != null) {
            val newIp = ipM.groupValues[1]
            setIp(ctx, newIp)
            playAckChirp(true)
            onReply("Done boss, PC IP saved.")
            return true
        }
        val isPc = Regex("\\b(pc|laptop|computer|desktop|windows)\\b").containsMatchIn(lc)
        if (!isPc) return false

        val pcCmd = mapToPcCmd(rawCmd, normCmd)
        val ip = getIp(ctx)
        Thread {
            var res = postCmd(ip, pcCmd)
            if (!res.first && ip != "127.0.0.1") {
                res = postCmd("127.0.0.1", pcCmd)
            }
            playAckChirp(res.first)
            val reply = if (res.first) {
                res.second
            } else {
                "Boss, PC connect nahi hua. Same Wi-Fi check karo."
            }
            onReply(reply)
        }.start()
        return true
    }
}
