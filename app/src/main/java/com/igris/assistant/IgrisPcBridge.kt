package com.igris.assistant

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

object IgrisPcBridge {
    private const val PREF = "igris_pc_bridge"
    private const val KEY_IP = "pc_ip"
    private const val KEY_MIRROR_WA = "mirror_whatsapp"
    private const val KEY_IGNORE_GROUPS = "ignore_group_chats"
    private const val KEY_LAST_BACKUP_TS = "last_backup_ts"
    private const val TTS_PREF = "igris_tts_settings"
    private const val KEY_TTS_ENGINE = "voice_engine"
    private const val KEY_EDGE_VOICE = "edge_tts_voice"
    private const val DEFAULT_EDGE_VOICE = "en-IN-PrabhatNeural"
    private const val DEFAULT_IP = "192.168.1.9"
    private const val PORT = 8765
    private const val DISCOVER_PORT = 8766
    private const val DAILY_BACKUP_MS = 24L * 60L * 60L * 1000L

    private val WA_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
    private val SENSITIVE_NOTIF_WORDS = listOf(
        "otp", "one time", "one-time", "verification code", "passcode",
        "password", "cvv", "pin:", "pin ", "debited", "credited",
        "debit card", "credit card", "upi ref", "bank txn", "net banking",
        "account balance", "txn alert"
    )
    private val SENSITIVE_NOTIF_RE = Regex("\\b(pin|otp|code)\\b[^\\d]{0,12}\\d{4,8}", RegexOption.IGNORE_CASE)
    private val GENERIC_WA_RE = Regex("^(checking for new messages|whatsapp web is currently active|\\d+\\s+new\\s+messages?|\\d+\\s+messages?\\s+from\\s+\\d+\\s+chats?)$", RegexOption.IGNORE_CASE)
    private val BACKUP_SECRET_KEY_RE = Regex("(api[_-]?key|secret|token|password|passwd|auth|groq[_-]?key|gemini[_-]?key|openai[_-]?key|bearer|cookie|credential)", RegexOption.IGNORE_CASE)
    private val BACKUP_SECRET_VAL_RE = Regex("\\b(?:gsk_[A-Za-z0-9_-]{12,}|AIza[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9_-]{16,})\\b")

    @Volatile private var lastNotifSig = ""
    @Volatile private var lastNotifAt = 0L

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

    private fun readPhoneClipboard(ctx: Context): String {
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim() ?: ""
        } catch (_: Exception) { "" }
    }

    private fun writePhoneClipboard(ctx: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("IGRIS PC Clipboard", text))
            } catch (_: Exception) {}
        }
    }

    private fun discoverUdp(timeoutMs: Int = 900): String? {
        var sock: DatagramSocket? = null
        return try {
            sock = DatagramSocket().apply {
                broadcast = true
                soTimeout = timeoutMs
            }
            val msg = "IGRIS_DISCOVER".toByteArray(Charsets.UTF_8)
            val pkt = DatagramPacket(msg, msg.size, InetAddress.getByName("255.255.255.255"), DISCOVER_PORT)
            sock.send(pkt)
            val buf = ByteArray(256)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            val reply = String(resp.data, 0, resp.length, Charsets.UTF_8)
            if (reply.startsWith("IGRIS_PC:")) resp.address?.hostAddress else null
        } catch (_: Exception) {
            null
        } finally {
            try { sock?.close() } catch (_: Exception) {}
        }
    }

    private fun detectLocalSubnetPrefix(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4 && (parts[0] == "192" || parts[0] == "10" || parts[0] == "172")) {
                            return "${parts[0]}.${parts[1]}.${parts[2]}"
                        }
                    }
                }
            }
            null
        } catch (_: Exception) { null }
    }

    private fun probeStatus(host: String, timeoutMs: Int = 1800): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$PORT/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
            }
            if (conn.responseCode in 200..299) {
                val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).readText()
                val obj = JSONObject(body)
                if (obj.has("cpu") || obj.has("host")) obj else null
            } else null
        } catch (_: Exception) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun scanSubnetForPc(prefix: String): String? {
        val found = AtomicReference<String?>(null)
        val pool = Executors.newFixedThreadPool(32)
        try {
            for (i in 1..254) {
                val candidate = "$prefix.$i"
                pool.submit {
                    if (found.get() != null) return@submit
                    try {
                        Socket().use { s ->
                            s.connect(InetSocketAddress(candidate, PORT), 220)
                        }
                        if (found.get() == null && probeStatus(candidate, 600) != null) {
                            found.compareAndSet(null, candidate)
                        }
                    } catch (_: Exception) {}
                }
            }
            pool.shutdown()
            pool.awaitTermination(4, TimeUnit.SECONDS)
        } catch (_: Exception) {
            pool.shutdownNow()
        }
        return found.get()
    }

    fun fetchStatusQuick(ctx: Context): JSONObject? {
        val saved = getIp(ctx)
        probeStatus(saved, 1500)?.let {
            pushPhoneStatusToHost(ctx, saved)
            return it
        }
        if (saved != "127.0.0.1") {
            probeStatus("127.0.0.1", 800)?.let {
                pushPhoneStatusToHost(ctx, "127.0.0.1")
                return it
            }
        }
        return null
    }

    private fun collectPhoneTelemetry(ctx: Context): JSONObject {
        val obj = JSONObject()
        try {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            obj.put("battery", bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
            obj.put("charging", bm.isCharging)
        } catch (_: Exception) {
            obj.put("battery", -1)
            obj.put("charging", false)
        }
        obj.put("device", Build.MODEL ?: "Android Phone")
        return obj
    }

    private fun resolveFastHost(ctx: Context): String? {
        val saved = getIp(ctx)
        if (probeStatus(saved, 1200) != null) return saved
        if (saved != "127.0.0.1" && probeStatus("127.0.0.1", 700) != null) return "127.0.0.1"
        val udpHost = discoverUdp(750)
        if (!udpHost.isNullOrBlank() && udpHost != saved && probeStatus(udpHost, 900) != null) {
            setIp(ctx, udpHost)
            return udpHost
        }
        return null
    }

    private fun pushPhoneStatusToHost(ctx: Context, host: String) {
        try {
            httpJson(host, "POST", "/phone_status", collectPhoneTelemetry(ctx), 2000)
        } catch (_: Exception) {}
    }

    fun pushPhoneStatusAsync(ctx: Context) {
        Thread {
            try {
                val host = resolveFastHost(ctx) ?: return@Thread
                pushPhoneStatusToHost(ctx, host)
            } catch (_: Exception) {}
        }.start()
    }

    fun mirrorPhoneCallAsync(ctx: Context, name: String, isSpam: Boolean, callState: String) {
        Thread {
            try {
                val host = resolveFastHost(ctx) ?: return@Thread
                val payload = JSONObject().apply {
                    put("name", name.take(60))
                    put("is_spam", isSpam)
                    put("state", callState)
                }
                httpJson(host, "POST", "/phone_call", payload, 1500)
            } catch (_: Exception) {}
        }.start()
    }

    fun getVoiceEngine(ctx: Context): String {
        val sp = ctx.getSharedPreferences(TTS_PREF, Context.MODE_PRIVATE)
        return sp.getString(KEY_TTS_ENGINE, "auto")?.ifBlank { "auto" } ?: "auto"
    }

    fun setVoiceEngine(ctx: Context, engine: String) {
        val clean = when (engine.lowercase()) {
            "edge", "android", "auto" -> engine.lowercase()
            else -> "auto"
        }
        ctx.getSharedPreferences(TTS_PREF, Context.MODE_PRIVATE).edit().putString(KEY_TTS_ENGINE, clean).apply()
    }

    fun getEdgeTtsVoice(ctx: Context): String {
        val sp = ctx.getSharedPreferences(TTS_PREF, Context.MODE_PRIVATE)
        return sp.getString(KEY_EDGE_VOICE, DEFAULT_EDGE_VOICE)?.ifBlank { DEFAULT_EDGE_VOICE } ?: DEFAULT_EDGE_VOICE
    }

    fun setEdgeTtsVoice(ctx: Context, voice: String) {
        val clean = when (voice.lowercase()) {
            "hi-in-madhurneural", "madhur" -> "hi-IN-MadhurNeural"
            "en-gb-ryanneural", "ryan" -> "en-GB-RyanNeural"
            else -> DEFAULT_EDGE_VOICE
        }
        ctx.getSharedPreferences(TTS_PREF, Context.MODE_PRIVATE).edit().putString(KEY_EDGE_VOICE, clean).apply()
    }

    fun fetchEdgeTtsMp3(ctx: Context, text: String, voice: String = DEFAULT_EDGE_VOICE, timeoutMs: Int = 2500): Pair<ByteArray?, String> {
        val clean = text.replace(Regex("[*_`#•▸]+"), "").replace(Regex("\\s+"), " ").trim().take(400)
        if (clean.isEmpty()) return null to "empty text"
        val host = resolveFastHost(ctx) ?: return null to "PC offline"
        var conn: HttpURLConnection? = null
        return try {
            val payload = JSONObject().put("text", clean).put("voice", voice.ifBlank { DEFAULT_EDGE_VOICE }).toString()
            conn = (URL("http://$host:$PORT/tts").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload) }
            val code = conn.responseCode
            if (code in 200..299) {
                val bytes = conn.inputStream.use { it.readBytes() }
                val cacheTag = conn.getHeaderField("X-TTS-Cache") ?: ""
                if (bytes.size > 256) bytes to (if (cacheTag.isNotBlank()) "cache:$cacheTag" else "ok")
                else null to "empty audio"
            } else {
                null to "HTTP $code"
            }
        } catch (e: Exception) {
            null to (e.message ?: "timeout")
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun getNotifMirrorPrefsJson(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return JSONObject()
            .put("mirrorWhatsapp", sp.getBoolean(KEY_MIRROR_WA, true))
            .put("ignoreGroups", sp.getBoolean(KEY_IGNORE_GROUPS, true))
            .toString()
    }

    fun setNotifMirrorPrefs(ctx: Context, mirrorWhatsapp: Boolean, ignoreGroups: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_MIRROR_WA, mirrorWhatsapp)
            .putBoolean(KEY_IGNORE_GROUPS, ignoreGroups)
            .apply()
    }

    fun shouldMirrorNotification(
        pkg: String,
        title: String,
        text: String,
        isGroup: Boolean,
        mirrorWhatsapp: Boolean,
        ignoreGroups: Boolean
    ): Boolean {
        if (!mirrorWhatsapp) return false
        if (pkg !in WA_PACKAGES) return false
        val t = title.trim()
        val m = text.trim()
        if (t.isEmpty() && m.isEmpty()) return false
        if (ignoreGroups && isGroup) return false
        if (GENERIC_WA_RE.matches(m) || GENERIC_WA_RE.matches(t)) return false
        val low = "$t $m".lowercase()
        if (SENSITIVE_NOTIF_WORDS.any { low.contains(it) }) return false
        if (SENSITIVE_NOTIF_RE.containsMatchIn(low)) return false
        return true
    }

    fun isGroupWhatsAppNotification(title: String, isGroupExtra: Boolean, convTitle: String?): Boolean {
        if (isGroupExtra) return true
        val ct = convTitle?.trim().orEmpty()
        if (ct.isNotEmpty() && ct != title.trim()) return true
        if (title.contains(":") && Regex("\\(\\d+\\s+messages?\\)", RegexOption.IGNORE_CASE).containsMatchIn(title)) return true
        return false
    }

    fun mirrorPhoneNotifAsync(
        ctx: Context,
        pkg: String,
        sender: String,
        text: String,
        isGroup: Boolean,
        timeStr: String
    ) {
        val sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val mirrorWa = sp.getBoolean(KEY_MIRROR_WA, true)
        val ignoreGroups = sp.getBoolean(KEY_IGNORE_GROUPS, true)
        if (!shouldMirrorNotification(pkg, sender, text, isGroup, mirrorWa, ignoreGroups)) return
        val cleanSender = sender.replace(Regex("\\s+"), " ").trim().take(48)
        val cleanText = text.replace(Regex("\\s+"), " ").trim().take(160)
        val sig = "$pkg|$cleanSender|$cleanText"
        val now = System.currentTimeMillis()
        synchronized(this) {
            if (sig == lastNotifSig && (now - lastNotifAt) < 10_000L) return
            lastNotifSig = sig
            lastNotifAt = now
        }
        val appCtx = ctx.applicationContext
        Thread {
            try {
                val host = resolveFastHost(appCtx) ?: return@Thread
                val payload = JSONObject().apply {
                    put("app", pkg)
                    put("sender", cleanSender)
                    put("text", cleanText)
                    put("time", timeStr.take(24))
                    put("is_group", isGroup)
                }
                httpJson(host, "POST", "/phone_notif", payload, 1500)
            } catch (_: Exception) {}
        }.start()
    }

    fun readLastMirroredMessage(ctx: Context, onReply: (String) -> Unit) {
        Thread {
            val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "GET", "/phone_notif/last", null, 3000) }
            if (!res.first) {
                onReply("PC connect nahi hua, isliye last mirrored message nahi mil paya.")
                return@Thread
            }
            val reply = res.second?.optString("reply")?.ifBlank { "PC par abhi koi mirrored WhatsApp message nahi hai." }
                ?: "PC par abhi koi mirrored WhatsApp message nahi hai."
            onReply(reply)
        }.start()
    }

    fun stripBackupSecrets(value: Any?): Any? {
        return when (value) {
            is JSONObject -> {
                val clean = JSONObject()
                val it = value.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    if (BACKUP_SECRET_KEY_RE.containsMatchIn(k)) continue
                    val v = value.opt(k)
                    val sv = stripBackupSecrets(v)
                    if (sv != null) clean.put(k, sv)
                }
                clean
            }
            is JSONArray -> {
                val arr = JSONArray()
                for (i in 0 until value.length()) {
                    arr.put(stripBackupSecrets(value.opt(i)))
                }
                arr
            }
            is String -> if (BACKUP_SECRET_VAL_RE.containsMatchIn(value)) "" else value
            else -> value
        }
    }

    fun getLastBackupInfoJson(ctx: Context): String {
        val ts = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getLong(KEY_LAST_BACKUP_TS, 0L)
        val due = (System.currentTimeMillis() - ts) >= DAILY_BACKUP_MS
        val iso = if (ts > 0L) {
            java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale("en", "IN")).format(java.util.Date(ts))
        } else "Never"
        return JSONObject().put("ts", ts).put("iso", iso).put("dueDaily", due).toString()
    }

    fun uploadBackupToPcAsync(ctx: Context, rawJson: String, auto: Boolean, onDone: (Boolean, String, Long) -> Unit) {
        val appCtx = ctx.applicationContext
        Thread {
            try {
                val parsed = JSONObject(rawJson)
                val sanitized = stripBackupSecrets(parsed) as? JSONObject ?: JSONObject()
                val host = if (auto) resolveFastHost(appCtx) else null
                val res = if (host != null) {
                    httpJson(host, "POST", "/backup", sanitized, 4500)
                } else if (!auto) {
                    runWithAutoDiscovery(appCtx) { h -> httpJson(h, "POST", "/backup", sanitized, 4500) }
                } else {
                    false to null
                }
                if (res.first && res.second?.optBoolean("ok", false) == true) {
                    val now = System.currentTimeMillis()
                    appCtx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putLong(KEY_LAST_BACKUP_TS, now).apply()
                    val label = java.text.SimpleDateFormat("dd MMM, hh:mm a", java.util.Locale("en", "IN")).format(java.util.Date(now))
                    onDone(true, "Backup saved on PC ($label)", now)
                } else {
                    val err = res.second?.optString("error")?.ifBlank { "PC offline ya backup fail." } ?: "PC offline — backup skip."
                    onDone(false, err, 0L)
                }
            } catch (e: Exception) {
                onDone(false, e.message ?: "Backup error", 0L)
            }
        }.start()
    }

    fun fetchBackupFromPcAsync(ctx: Context, onDone: (Boolean, String, String) -> Unit) {
        val appCtx = ctx.applicationContext
        Thread {
            try {
                val res = runWithAutoDiscovery(appCtx) { h -> httpJson(h, "GET", "/backup", null, 4500) }
                if (!res.first) {
                    onDone(false, "PC connect nahi hua. Same Wi-Fi check karo.", "")
                    return@Thread
                }
                val ok = res.second?.optBoolean("ok", false) == true
                val backupObj = res.second?.optJSONObject("backup")
                val dataObj = backupObj?.optJSONObject("data")
                if (ok && dataObj != null) {
                    val sanitized = stripBackupSecrets(dataObj) as? JSONObject ?: JSONObject()
                    onDone(true, "Backup fetched from PC", sanitized.toString())
                } else {
                    val err = res.second?.optString("reply")?.ifBlank { res.second?.optString("error", "No backup found") } ?: "No backup found"
                    onDone(false, err, "")
                }
            } catch (e: Exception) {
                onDone(false, e.message ?: "Restore error", "")
            }
        }.start()
    }

    fun syncBrainWithPc(
        ctx: Context,
        tasksJson: String,
        memoryJson: String,
        onMerged: (String, String) -> Unit
    ) {
        Thread {
            try {
                val host = resolveFastHost(ctx) ?: return@Thread
                pushPhoneStatusToHost(ctx, host)
                val tArr = try { JSONArray(tasksJson) } catch (_: Exception) { JSONArray() }
                val mArr = try { JSONArray(memoryJson) } catch (_: Exception) { JSONArray() }
                val tRes = httpJson(host, "POST", "/tasks", JSONObject().put("action", "sync").put("items", tArr), 3500)
                val mRes = httpJson(host, "POST", "/memory", JSONObject().put("action", "sync").put("items", mArr), 3500)
                val mergedTasks = tRes.second?.optJSONArray("tasks")?.toString() ?: return@Thread
                val mergedMem = mRes.second?.optJSONArray("memory")?.toString() ?: return@Thread
                if (tRes.first && mRes.first) {
                    onMerged(mergedTasks, mergedMem)
                }
            } catch (_: Exception) {}
        }.start()
    }

    private fun httpJson(
        host: String,
        method: String,
        path: String,
        payload: JSONObject? = null,
        readTimeoutMs: Int = 8500
    ): Pair<Boolean, JSONObject?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL("http://$host:$PORT$path").openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 3000
                readTimeout = readTimeoutMs
                if (payload != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (payload != null) {
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(payload.toString()) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: "{}"
            if (code in 200..299) {
                Pair(true, try { JSONObject(body) } catch (_: Exception) { JSONObject() })
            } else {
                Pair(false, JSONObject().put("reply", "PC error $code"))
            }
        } catch (e: Exception) {
            Pair(false, JSONObject().put("error", e.message ?: "unreachable"))
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun runWithAutoDiscovery(
        ctx: Context,
        call: (String) -> Pair<Boolean, JSONObject?>
    ): Pair<Boolean, JSONObject?> {
        val saved = getIp(ctx)
        var res = call(saved)
        if (res.first) return res
        if (saved != "127.0.0.1") {
            res = call("127.0.0.1")
            if (res.first) return res
        }
        val udpHost = discoverUdp()
        if (!udpHost.isNullOrBlank() && udpHost != saved) {
            res = call(udpHost)
            if (res.first) {
                setIp(ctx, udpHost)
                return res
            }
        }
        val prefix = detectLocalSubnetPrefix()
        if (!prefix.isNullOrBlank()) {
            val scanned = scanSubnetForPc(prefix)
            if (!scanned.isNullOrBlank() && scanned != saved && scanned != udpHost) {
                res = call(scanned)
                if (res.first) {
                    setIp(ctx, scanned)
                    return res
                }
            }
        }
        return res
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
        val numM = Regex("\\b(\\d{1,3})\\b").find(lc)
        val wantsMedia = Regex("\\b(play|laga|lagao|lagado|chala|chalao|chalado|baja|bajao|video|gaana|gana|song|music)\\b").containsMatchIn(lc)
        if (wantsMedia) {
            val q = extractPlayQuery(raw)
            val isLat = Regex("\\b(latest|new|naya|recent|aaj)\\b").containsMatchIn(lc)
            if (q.isNotBlank()) return if (isLat) "play latest $q" else "play $q"
        }
        return when {
            lc.contains("cancel shutdown") || lc.contains("abort shutdown") -> "cancel shutdown"
            lc.contains("shutdown") && lc.contains("confirm") -> "shutdown confirm"
            lc.contains("shutdown") -> "shutdown"
            (lc.contains("restart") || lc.contains("reboot")) && lc.contains("confirm") -> "restart confirm"
            lc.contains("restart") || lc.contains("reboot") -> "restart"
            (lc.contains("chrome") || lc.contains("browser")) && (lc.contains("band") || lc.contains("close") || lc.contains("kill")) -> "close chrome"
            (lc.contains("app") || lc.contains("window")) && (lc.contains("band") || lc.contains("close")) -> "close app"
            lc.contains("sleep") || lc.contains("so ja") -> "sleep"
            lc.contains("lock") -> "lock"
            lc.contains("brightness") && numM != null -> "brightness ${numM.groupValues[1]}"
            lc.contains("brightness") && (lc.contains("up") || lc.contains("badha") || lc.contains("increase")) -> "brightness up"
            lc.contains("brightness") -> "brightness down"
            Regex("\\b(vol|volume|awaz|sound)\\b").containsMatchIn(lc) && numM != null -> "vol set ${numM.groupValues[1]}"
            lc.contains("mute") || lc.contains("unmute") -> "mute"
            lc.contains("vol up") || lc.contains("volume badhao") || lc.contains("awaz badhao") || lc.contains("sound up") -> "vol up"
            lc.contains("vol down") || lc.contains("volume kam") || lc.contains("awaz kam") || lc.contains("sound down") -> "vol down"
            lc.contains("clean") || lc.contains("sort") || lc.contains("saaf") -> "clean downloads"
            lc.contains("download") -> "downloads"
            lc.contains("youtube") -> {
                val q = extractPlayQuery(raw)
                val isLat = Regex("\\b(latest|new|naya|recent|aaj)\\b").containsMatchIn(lc)
                if (q.isNotBlank()) (if (isLat) "play latest $q" else "play $q") else "open youtube"
            }
            lc.contains("chrome") || lc.contains("browser") -> "open chrome"
            lc.contains("screenshot") || lc.contains("screen shot") || lc.contains("shot") -> "screenshot"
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

    private fun setPhoneVolumePct(ctx: Context, pct: Int) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val target = ((max * pct.coerceIn(0, 100)) / 100).coerceIn(0, max)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Exception) {}
    }

    private fun setPhoneBrightnessPct(ctx: Context, pct: Int) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.System.canWrite(ctx)) return
            val val255 = ((255 * pct.coerceIn(5, 100)) / 100).coerceIn(10, 255)
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            Settings.System.putInt(ctx.contentResolver, Settings.System.SCREEN_BRIGHTNESS, val255)
        } catch (_: Exception) {}
    }

    private fun enablePhoneDndOrSilent(ctx: Context) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                return
            }
        } catch (_: Exception) {}
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.ringerMode = AudioManager.RINGER_MODE_VIBRATE
        } catch (_: Exception) {}
    }

    private fun applyPhoneMacro(ctx: Context, mode: String): String {
        return when (mode) {
            "coding" -> {
                enablePhoneDndOrSilent(ctx)
                "Phone Coding Mode (DND/Vibrate)"
            }
            "gaming" -> {
                enablePhoneDndOrSilent(ctx)
                setPhoneBrightnessPct(ctx, 100)
                setPhoneVolumePct(ctx, 90)
                "Phone Gaming Mode (DND, Bright 100%, Vol 90%)"
            }
            "night chill" -> {
                enablePhoneDndOrSilent(ctx)
                setPhoneBrightnessPct(ctx, 20)
                setPhoneVolumePct(ctx, 45)
                "Phone Night Chill (DND, Bright 20%, Vol 45%)"
            }
            else -> "Phone ready"
        }
    }

    fun uploadFileUriToPc(ctx: Context, uri: Uri, onReply: (String) -> Unit) {
        Thread {
            val maxBytes = 50L * 1024L * 1024L
            var displayName = "beam_${System.currentTimeMillis()}.bin"
            try {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cur ->
                    if (cur.moveToFirst()) {
                        val idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cur.getString(idx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                    }
                }
            } catch (_: Exception) {}

            val bytes = try {
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16384)
                var total = 0L
                ctx.contentResolver.openInputStream(uri)?.use { inp ->
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > maxBytes) {
                            playAckChirp(false)
                            onReply("File 50 MB limit se badi hai.")
                            return@Thread
                        }
                        out.write(buf, 0, n)
                    }
                } ?: run {
                    playAckChirp(false)
                    onReply("File read nahi ho saki.")
                    return@Thread
                }
                out.toByteArray()
            } catch (e: Exception) {
                playAckChirp(false)
                onReply("File error: ${e.message ?: "read failed"}")
                return@Thread
            }

            if (bytes.isEmpty()) {
                playAckChirp(false)
                onReply("Selected file khaali hai.")
                return@Thread
            }

            val encName = URLEncoder.encode(displayName, "UTF-8")
            val res = runWithAutoDiscovery(ctx) { host ->
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("http://$host:$PORT/beam/upload?name=$encName").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 4000
                        readTimeout = 30000
                        doOutput = true
                        setFixedLengthStreamingMode(bytes.size)
                        setRequestProperty("Content-Type", "application/octet-stream")
                        setRequestProperty("X-Filename", displayName)
                    }
                    conn.outputStream.use { it.write(bytes) }
                    val code = conn.responseCode
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: "{}"
                    val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                    Pair(code in 200..299, obj)
                } catch (e: Exception) {
                    Pair(false, JSONObject().put("error", e.message ?: "upload failed"))
                } finally {
                    try { conn?.disconnect() } catch (_: Exception) {}
                }
            }
            val ok = res.first && (res.second?.optBoolean("ok", false) == true)
            playAckChirp(ok)
            val reply = if (res.first) {
                res.second?.optString("reply")?.ifBlank { res.second?.optString("error", "Upload failed") } ?: "File bhej di!"
            } else {
                "Boss, PC connect nahi hua. Same Wi-Fi check karo."
            }
            onReply(reply)
        }.start()
    }

    private fun fetchAndOpenLatestScreenshot(ctx: Context): String {
        val outDir = File(ctx.cacheDir, "screenshots").apply { mkdirs() }
        val outFile = File(outDir, "latest_pc.png")
        val res = runWithAutoDiscovery(ctx) { host ->
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("http://$host:$PORT/beam/latest_screenshot").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 3000
                    readTimeout = 10000
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    conn.inputStream.use { inp ->
                        FileOutputStream(outFile).use { out -> inp.copyTo(out) }
                    }
                    Pair(true, JSONObject().put("ok", true))
                } else {
                    val body = conn.errorStream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).readText() } ?: "{}"
                    val obj = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                    Pair(true, obj.put("ok", false))
                }
            } catch (e: Exception) {
                Pair(false, JSONObject().put("error", e.message ?: "unreachable"))
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        if (!res.first) {
            playAckChirp(false)
            return "Boss, PC connect nahi hua. Same Wi-Fi check karo."
        }
        if (res.second?.optBoolean("ok", false) != true || !outFile.exists() || outFile.length() == 0L) {
            playAckChirp(false)
            return res.second?.optString("reply")?.ifBlank { "PC par abhi koi screenshot nahi mila." } ?: "PC par abhi koi screenshot nahi mila."
        }
        return try {
            val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/png")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(viewIntent)
            playAckChirp(true)
            "Latest PC screenshot phone par khol diya."
        } catch (e: Exception) {
            playAckChirp(false)
            "Screenshot viewer error: ${e.message ?: "failed"}"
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

        // Cross-device macro modes ("coding mode", "gaming mode", "night chill")
        val macroMode = when {
            lc.contains("coding mode") -> "coding"
            lc.contains("gaming mode") -> "gaming"
            lc.contains("night chill") -> "night chill"
            else -> null
        }
        if (macroMode != null) {
            val phoneNote = applyPhoneMacro(ctx, macroMode)
            Thread {
                val payload = JSONObject().put("mode", macroMode)
                val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "POST", "/macro", payload) }
                playAckChirp(true)
                val pcNote = if (res.first) {
                    res.second?.optString("reply", "PC synced") ?: "PC synced"
                } else {
                    "PC offline — skipped"
                }
                onReply("$phoneNote | $pcNote")
            }.start()
            return true
        }

        // Fetch & read last mirrored WhatsApp message from PC ("last message padho")
        val wantsLastMsg = Regex("(last\\s+message\\s+padho|aakhri\\s+message\\s+padho|last\\s+whatsapp\\s+message|read\\s+last\\s+message|aakhri\\s+message\\s+kya)").containsMatchIn(lc)
        if (wantsLastMsg) {
            readLastMirroredMessage(ctx) { reply ->
                playAckChirp(!reply.startsWith("PC connect nahi"))
                onReply(reply)
            }
            return true
        }

        // Fetch & show latest PC screenshot on phone ("pc screenshot phone pe dikhao")
        val wantsShowShot = Regex("(pc\\s+screenshot\\s+(?:phone|mobile)|pc\\s+ka\\s+screenshot\\s+dikhao|show\\s+pc\\s+screenshot|screenshot\\s+phone\\s+pe\\s+dikhao)").containsMatchIn(lc)
        if (wantsShowShot) {
            Thread {
                val reply = fetchAndOpenLatestScreenshot(ctx)
                onReply(reply)
            }.start()
            return true
        }

        // Screen AI Vision ("pc screen pe kya hai", "ye error fix batao")
        val wantsVision = Regex("(pc\\s+screen|screen\\s+pe\\s+kya|screen\\s+dekho|ye\\s+error\\s+fix|error\\s+fix\\s+batao|screen\\s+error)").containsMatchIn(lc)
        if (wantsVision) {
            Thread {
                val payload = JSONObject().put("prompt", "")
                val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "POST", "/screen_vision", payload, 22000) }
                playAckChirp(res.first && (res.second?.optBoolean("ok", false) == true))
                val reply = if (res.first) {
                    res.second?.optString("reply")?.ifBlank { res.second?.optString("error", "Screen check fail hua.") } ?: "Screen check fail hua."
                } else {
                    "Boss, PC connect nahi hua. Same Wi-Fi check karo."
                }
                onReply(reply)
            }.start()
            return true
        }

        // Clipboard & Link Beam
        val wantsOpenLink = Regex("(link\\s+pc|pc\\s+pe\\s+.*link|open\\s+link\\s+on\\s+pc|ye\\s+link\\s+pc)").containsMatchIn(lc)
        if (wantsOpenLink) {
            val phoneClip = readPhoneClipboard(ctx)
            val urlMatch = Regex("https?://\\S+").find(rawCmd) ?: Regex("https?://\\S+").find(phoneClip)
            if (urlMatch == null) {
                playAckChirp(false)
                onReply("Clipboard ya command me koi valid link nahi mila.")
                return true
            }
            val url = urlMatch.value.trimEnd('.', ',', ')')
            Thread {
                val payload = JSONObject().put("url", url)
                val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "POST", "/open_url", payload) }
                playAckChirp(res.first && (res.second?.optBoolean("ok", false) == true))
                val reply = if (res.first) res.second?.optString("reply", "Done boss, link PC par khol diya.") ?: "Done boss."
                else "Boss, PC connect nahi hua. Same Wi-Fi check karo."
                onReply(reply)
            }.start()
            return true
        }

        val wantsSendClip = Regex("(clipboard\\s+pc\\s+pe\\s+bhejo|clipboard\\s+.*pc.*bhejo|pc\\s+clipboard\\s+bhejo|send\\s+clipboard\\s+to\\s+pc)").containsMatchIn(lc)
        if (wantsSendClip) {
            val phoneClip = readPhoneClipboard(ctx)
            if (phoneClip.isBlank()) {
                playAckChirp(false)
                onReply("Phone clipboard khaali hai, boss.")
                return true
            }
            Thread {
                val payload = JSONObject().put("text", phoneClip)
                val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "POST", "/clipboard", payload) }
                playAckChirp(res.first && (res.second?.optBoolean("ok", false) == true))
                val reply = if (res.first) res.second?.optString("reply", "Clipboard PC par bhej diya.") ?: "Done boss."
                else "Boss, PC connect nahi hua. Same Wi-Fi check karo."
                onReply(reply)
            }.start()
            return true
        }

        val wantsGetClip = Regex("(pc\\s+clipboard|clipboard\\s+pc\\s+se|get\\s+pc\\s+clipboard)").containsMatchIn(lc)
        if (wantsGetClip) {
            Thread {
                val res = runWithAutoDiscovery(ctx) { host -> httpJson(host, "GET", "/clipboard") }
                if (!res.first) {
                    playAckChirp(false)
                    onReply("Boss, PC connect nahi hua. Same Wi-Fi check karo.")
                    return@Thread
                }
                val obj = res.second
                val ok = obj?.optBoolean("ok", false) == true
                val txt = obj?.optString("text", "") ?: ""
                if (ok && txt.isNotBlank()) writePhoneClipboard(ctx, txt)
                playAckChirp(ok)
                val reply = if (ok && txt.isNotBlank()) "PC clipboard copied: ${txt.take(90)}"
                else obj?.optString("reply", "PC clipboard khaali hai.") ?: "PC clipboard khaali hai."
                onReply(reply)
            }.start()
            return true
        }

        val isChromeClose = Regex("\\b(chrome|browser)\\b").containsMatchIn(lc) && Regex("\\b(band|close|kill)\\b").containsMatchIn(lc)
        val isPc = isChromeClose || Regex("\\b(pc|laptop|computer|desktop|windows)\\b").containsMatchIn(lc)
        if (!isPc) return false

        val pcCmd = mapToPcCmd(rawCmd, normCmd)
        Thread {
            val payload = JSONObject().put("cmd", pcCmd)
            val res = runWithAutoDiscovery(ctx) { host ->
                pushPhoneStatusToHost(ctx, host)
                httpJson(host, "POST", "/cmd", payload)
            }
            playAckChirp(res.first)
            val reply = if (res.first) {
                res.second?.optString("reply", "Done, boss.") ?: "Done, boss."
            } else {
                "Boss, PC connect nahi hua. Same Wi-Fi check karo."
            }
            onReply(reply)
        }.start()
        return true
    }
}
