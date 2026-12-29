package com.igris.assistant

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object IgrisUpdater {
    private const val API_LATEST = "https://api.github.com/repos/lokkking1-beep/igris-android/releases/latest"
    private const val AUTO_PREFS_NAME = "igris_updater"
    private const val KEY_AUTO_ENABLED = "auto_update_enabled"
    private const val KEY_AUTO_LAST_CHECK = "auto_check_last_ms"
    private const val KEY_AUTO_RL_UNTIL = "auto_rl_until_ms"
    private const val KEY_MUTED_BUILD = "muted_build"
    private const val KEY_MUTED_UNTIL = "muted_until_ms"
    private const val KEY_CACHED_APK_BUILD = "cached_apk_build"
    private const val KEY_CACHED_APK_SHA256 = "cached_apk_sha256"
    private const val KEY_PENDING_PROMPT_BUILD = "pending_prompt_build"
    private const val KEY_PENDING_PROMPT_AT = "pending_prompt_at_ms"

    const val AUTO_CHECK_COOLDOWN_MS = 30L * 60L * 1000L
    const val RATE_LIMIT_BACKOFF_MS = 30L * 60L * 1000L
    const val CANCEL_MUTE_MS = 24L * 60L * 60L * 1000L
    const val REQUEST_INSTALL_PROMPT = 9442
    private const val MIN_APK_BYTES = 20L * 1024L * 1024L

    @Volatile private var updateInFlight = false

    fun getInstalledBuild(ctx: Context): Int {
        return try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pi.versionCode
        } catch (_: Exception) { 0 }
    }

    fun isAutoUpdateEnabled(ctx: Context): Boolean {
        return try {
            ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_ENABLED, true)
        } catch (_: Exception) { true }
    }

    fun setAutoUpdateEnabled(ctx: Context, enabled: Boolean) {
        try {
            ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_AUTO_ENABLED, enabled)
                .apply()
        } catch (_: Exception) {}
    }

    fun canRunAutoCheck(ctx: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (!isAutoUpdateEnabled(ctx)) return false
        val sp = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
        if (nowMs < sp.getLong(KEY_AUTO_RL_UNTIL, 0L)) return false
        val last = sp.getLong(KEY_AUTO_LAST_CHECK, 0L)
        if (last > 0L && nowMs - last < AUTO_CHECK_COOLDOWN_MS) return false
        return true
    }

    fun isBuildPromptMuted(ctx: Context, buildNum: Int, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (buildNum <= 0) return false
        val sp = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
        val mutedBuild = sp.getInt(KEY_MUTED_BUILD, 0)
        val mutedUntil = sp.getLong(KEY_MUTED_UNTIL, 0L)
        return mutedBuild == buildNum && nowMs < mutedUntil
    }

    fun muteBuildPrompt(ctx: Context, buildNum: Int, nowMs: Long = System.currentTimeMillis()) {
        if (buildNum <= 0) return
        try {
            ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_MUTED_BUILD, buildNum)
                .putLong(KEY_MUTED_UNTIL, nowMs + CANCEL_MUTE_MS)
                .apply()
        } catch (_: Exception) {}
    }

    fun isSafeToAutoUpdateNow(ctx: Context): Boolean {
        return try {
            if (IgrisWakeService.orbActive) return false
            if (IgrisCallAnnouncer.isCallSessionActive()) return false
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
            if (km?.isKeyguardLocked == true) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    fun handleInstallPromptResult(ctx: Context, resultCode: Int) {
        val sp = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
        val pending = sp.getInt(KEY_PENDING_PROMPT_BUILD, 0)
        sp.edit().remove(KEY_PENDING_PROMPT_BUILD).remove(KEY_PENDING_PROMPT_AT).apply()
        if (pending > 0 && pending > getInstalledBuild(ctx) && resultCode != android.app.Activity.RESULT_OK) {
            muteBuildPrompt(ctx, pending)
        }
    }

    fun checkPendingInstallCancelOnResume(ctx: Context) {
        val sp = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
        val pending = sp.getInt(KEY_PENDING_PROMPT_BUILD, 0)
        val at = sp.getLong(KEY_PENDING_PROMPT_AT, 0L)
        if (pending <= 0) return
        val elapsed = System.currentTimeMillis() - at
        // If user returned to MainActivity > 1.5s after opening PackageInstaller and build did not upgrade, mute 24h
        if (elapsed > 1500L) {
            sp.edit().remove(KEY_PENDING_PROMPT_BUILD).remove(KEY_PENDING_PROMPT_AT).apply()
            if (pending > getInstalledBuild(ctx)) {
                muteBuildPrompt(ctx, pending)
            }
        }
    }

    private fun extractSha256FromReleaseJson(json: JSONObject): String {
        val shaRe = Regex("(?i)(?:sha-?256[:\\s]+)?([0-9a-f]{64})")
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                val name = a.optString("name", "").lowercase(java.util.Locale.ROOT)
                if (name.endsWith(".apk")) {
                    val digest = a.optString("digest", "").trim()
                    val m = Regex("(?i)^(?:sha256:)?([0-9a-f]{64})$").find(digest)
                    if (m != null) return m.groupValues[1].lowercase(java.util.Locale.ROOT)
                }
            }
        }
        val body = json.optString("body", "")
        val bm = Regex("(?i)sha-?256[^0-9a-f]{0,12}([0-9a-f]{64})").find(body)
        return bm?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT) ?: shaRe.takeIf { body.contains("sha", true) }?.find(body)?.groupValues?.get(1)?.lowercase(java.util.Locale.ROOT).orEmpty()
    }

    private fun sha256File(file: File): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { inp ->
            val buf = ByteArray(16384)
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val digest = md.digest()
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF))
        return sb.toString()
    }

    private fun hasVerifiedCachedApk(ctx: Context, outFile: File, latestBuild: Int, expectedSha256: String): Boolean {
        return try {
            if (latestBuild <= 0 || !outFile.exists() || outFile.length() < MIN_APK_BYTES) return false
            val sp = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
            if (sp.getInt(KEY_CACHED_APK_BUILD, 0) != latestBuild) return false
            val storedHash = sp.getString(KEY_CACHED_APK_SHA256, "").orEmpty()
            val targetHash = expectedSha256.ifBlank { storedHash }
            if (targetHash.isNotBlank() && sha256File(outFile) != targetHash) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun openInstallPrompt(ctx: Context, outFile: File, latestBuild: Int, isAuto: Boolean, onStatus: (String) -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
            onStatus("Allow 'Install unknown apps' permission, phir Update tap karo.")
            if (!isAuto) {
                val pi = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${ctx.packageName}")
                ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                ctx.startActivity(pi)
            }
            return
        }
        if (latestBuild > 0) {
            ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(KEY_PENDING_PROMPT_BUILD, latestBuild)
                .putLong(KEY_PENDING_PROMPT_AT, System.currentTimeMillis())
                .apply()
        }
        onStatus("Opening installer...")
        val apkUri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
        }
        if (ctx is android.app.Activity) {
            @Suppress("DEPRECATION")
            ctx.startActivityForResult(installIntent, REQUEST_INSTALL_PROMPT)
        } else {
            installIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(installIntent)
        }
        onStatus("Tap 'Update' on Android popup!")
    }

    fun checkAndUpdate(ctx: Context, onStatus: (String) -> Unit) {
        checkAndUpdate(ctx, isAuto = false, onUiReady = null, onStatus = onStatus)
    }

    fun checkAndUpdate(
        ctx: Context,
        isAuto: Boolean,
        onUiReady: ((String) -> Unit)? = null,
        onStatus: (String) -> Unit
    ) {
        val nowMs = System.currentTimeMillis()
        if (isAuto) {
            if (!isAutoUpdateEnabled(ctx)) return
            if (!isSafeToAutoUpdateNow(ctx)) return
            if (!canRunAutoCheck(ctx, nowMs)) return
        }
        if (updateInFlight) return
        updateInFlight = true
        if (isAuto) {
            ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_AUTO_LAST_CHECK, nowMs)
                .apply()
        }

        Thread {
            try {
                val installed = getInstalledBuild(ctx)
                if (!isAuto) onStatus("Checking GitHub (installed #$installed)...")

                var title = ""
                var tag = ""
                var latestBuild = 0
                var apkUrl = ""
                var expectedSha256 = ""

                // 1. Primary: Rate-limit-free GitHub web redirect (no api.github.com 60/hr limit)
                try {
                    val rConn = (URL("https://github.com/lokkking1-beep/igris-android/releases/latest").openConnection() as HttpURLConnection).apply {
                        requestMethod = "HEAD"
                        instanceFollowRedirects = false
                        connectTimeout = 10000
                        readTimeout = 10000
                        setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                    }
                    val rCode = rConn.responseCode
                    val loc = rConn.getHeaderField("Location") ?: ""
                    rConn.disconnect()
                    if (rCode in setOf(301, 302, 303, 307, 308) && loc.contains("/tag/")) {
                        val parsedTag = loc.substringAfter("/tag/").substringBefore("?").substringBefore("#").trim()
                        val nm = Regex("(\\d+)").findAll(parsedTag).lastOrNull()
                        val parsedBuild = nm?.groupValues?.get(1)?.toIntOrNull() ?: 0
                        if (parsedTag.isNotBlank() && parsedBuild > 0) {
                            tag = parsedTag
                            title = parsedTag
                            latestBuild = parsedBuild
                            apkUrl = "https://github.com/lokkking1-beep/igris-android/releases/latest/download/app-debug.apk"
                        }
                    }
                } catch (_: Exception) {}

                // 2. Fallback / SHA-256 metadata lookup via GitHub REST API (honors 403/429 backoff for auto checks)
                val autoPrefs = ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                val rlActive = isAuto && System.currentTimeMillis() < autoPrefs.getLong(KEY_AUTO_RL_UNTIL, 0L)
                if (!rlActive && (apkUrl.isBlank() || latestBuild == 0 || latestBuild > installed)) {
                    try {
                        val conn = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
                            requestMethod = "GET"
                            connectTimeout = 15000
                            readTimeout = 15000
                            setRequestProperty("Accept", "application/vnd.github+json")
                            setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                        }
                        val code = conn.responseCode
                        if (code == 403 || code == 429) {
                            conn.disconnect()
                            autoPrefs.edit().putLong(KEY_AUTO_RL_UNTIL, System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS).apply()
                            if (apkUrl.isBlank()) {
                                if (!isAuto) onStatus("GitHub check failed (HTTP $code)")
                                return@Thread
                            }
                        } else if (code !in 200..299) {
                            conn.disconnect()
                            if (apkUrl.isBlank()) {
                                if (!isAuto) onStatus("GitHub check failed (HTTP $code)")
                                return@Thread
                            }
                        } else {
                            val body = conn.inputStream.bufferedReader().use { it.readText() }
                            conn.disconnect()
                            val json = JSONObject(body)
                            if (title.isBlank()) title = json.optString("name", "")
                            if (tag.isBlank()) tag = json.optString("tag_name", "")
                            if (latestBuild == 0) {
                                val numMatch = Regex("(\\d+)").findAll("$title $tag").lastOrNull()
                                latestBuild = numMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            }
                            expectedSha256 = extractSha256FromReleaseJson(json)
                            if (apkUrl.isBlank()) {
                                val assets = json.optJSONArray("assets")
                                if (assets != null) {
                                    for (i in 0 until assets.length()) {
                                        val a = assets.getJSONObject(i)
                                        val name = a.optString("name", "").lowercase(java.util.Locale.ROOT)
                                        if (name.endsWith(".apk")) {
                                            apkUrl = a.optString("browser_download_url", "")
                                            break
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        if (apkUrl.isBlank()) {
                            if (!isAuto) onStatus("GitHub check failed (network)")
                            return@Thread
                        }
                    }
                }

                if (apkUrl.isBlank()) {
                    if (!isAuto) onStatus("Latest release mein APK nahi mila.")
                    return@Thread
                }

                // Up to date APK -> for Auto-Update, silently check & stage live_index.html without force reload!
                if (latestBuild > 0 && latestBuild <= installed) {
                    if (isAuto) {
                        if (!isAutoUpdateEnabled(ctx) || !isSafeToAutoUpdateNow(ctx)) return@Thread
                        updateLiveHtmlSilentIfChanged(ctx, onStatus) { newUrl ->
                            onUiReady?.invoke(newUrl)
                        }
                    } else {
                        onStatus("Up to date! (Build #$installed)")
                    }
                    return@Thread
                }

                // New APK available
                if (isAuto) {
                    if (!isAutoUpdateEnabled(ctx) || !isSafeToAutoUpdateNow(ctx)) return@Thread
                    if (isBuildPromptMuted(ctx, latestBuild)) return@Thread
                }

                val outDir = File(ctx.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(outDir, "app-debug.apk")
                val tmpFile = File(outDir, "app-debug.apk.tmp")

                // Reuse already downloaded & verified APK for the same build (no duplicate download!)
                if (hasVerifiedCachedApk(ctx, outFile, latestBuild, expectedSha256)) {
                    if (isAuto && !isSafeToAutoUpdateNow(ctx)) return@Thread
                    openInstallPrompt(ctx, outFile, latestBuild, isAuto, onStatus)
                    return@Thread
                }

                onStatus(if (isAuto) "Auto-downloading Build #$latestBuild..." else "Downloading Build #${if (latestBuild > 0) latestBuild else "latest"}...")
                if (tmpFile.exists()) tmpFile.delete()

                var curUrl = apkUrl
                var dlConn: HttpURLConnection? = null
                val redirectCodes = setOf(301, 302, 303, 307, 308)
                for (hop in 0..5) {
                    val c = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 20000
                        readTimeout = 45000
                        setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                    }
                    val rc = c.responseCode
                    if (rc in redirectCodes) {
                        val loc = c.getHeaderField("Location")
                        c.disconnect()
                        if (loc.isNullOrBlank()) {
                            onStatus("Download failed: empty redirect (HTTP $rc)")
                            return@Thread
                        }
                        curUrl = URL(URL(curUrl), loc).toString()
                        continue
                    }
                    if (rc !in 200..299) {
                        c.disconnect()
                        if (rc == 403 || rc == 429) {
                            autoPrefs.edit().putLong(KEY_AUTO_RL_UNTIL, System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS).apply()
                        }
                        onStatus("Download failed (HTTP $rc)")
                        return@Thread
                    }
                    dlConn = c
                    break
                }
                val finalConn = dlConn ?: run {
                    onStatus("Download failed: too many redirects")
                    return@Thread
                }
                val total = finalConn.contentLengthLong
                var downloaded = 0L
                var lastPct = -1
                try {
                    finalConn.inputStream.use { inp ->
                        FileOutputStream(tmpFile).use { out ->
                            val buf = ByteArray(16384)
                            while (true) {
                                if (isAuto && !isAutoUpdateEnabled(ctx)) {
                                    throw InterruptedException("Auto-update disabled")
                                }
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n
                                if (!isAuto && total > 0) {
                                    val pct = ((downloaded * 100) / total).toInt()
                                    if (pct != lastPct && (pct % 5 == 0 || pct == 100)) {
                                        lastPct = pct
                                        onStatus("Downloading update: $pct%")
                                    }
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    tmpFile.delete()
                    if (!isAuto) onStatus("Download error: ${e.message ?: "network interrupted"}")
                    return@Thread
                } finally {
                    finalConn.disconnect()
                }

                if (downloaded < MIN_APK_BYTES) {
                    tmpFile.delete()
                    onStatus("Download failed: APK too small (${downloaded / (1024 * 1024)} MB)")
                    return@Thread
                }
                if (total > 0L && downloaded != total) {
                    tmpFile.delete()
                    onStatus("Download incomplete (${downloaded / (1024 * 1024)}/${total / (1024 * 1024)} MB)")
                    return@Thread
                }

                val actualSha256 = sha256File(tmpFile)
                if (expectedSha256.isNotBlank() && actualSha256 != expectedSha256) {
                    tmpFile.delete()
                    onStatus("Download failed: SHA-256 mismatch")
                    return@Thread
                }

                if (outFile.exists() && !outFile.delete()) {
                    tmpFile.delete()
                    onStatus("Update error: old APK replace nahi ho saka")
                    return@Thread
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.delete()
                    onStatus("Update error: APK save nahi ho saka")
                    return@Thread
                }
                if (latestBuild > 0) {
                    autoPrefs.edit()
                        .putInt(KEY_CACHED_APK_BUILD, latestBuild)
                        .putString(KEY_CACHED_APK_SHA256, actualSha256)
                        .apply()
                }

                if (isAuto && (!isAutoUpdateEnabled(ctx) || !isSafeToAutoUpdateNow(ctx))) {
                    return@Thread
                }
                openInstallPrompt(ctx, outFile, latestBuild, isAuto, onStatus)
            } catch (e: Exception) {
                if (!isAuto) onStatus("Update error: ${e.message ?: "unknown"}")
            } finally {
                updateInFlight = false
            }
        }.start()
    }

    private const val RAW_INDEX_URL = "https://raw.githubusercontent.com/lokkking1-beep/igris-android/main/app/src/main/assets/index.html"

    private const val PREFS_NAME = "igris_updater_prefs"
    private const val KEY_LIVE_UI_BUILD = "live_index_apk_build"
    private const val KEY_LIVE_UI_SHA256 = "live_index_sha256"
    private const val MIN_LIVE_HTML_BYTES = 50_000

    private fun sha256Hex(bytes: ByteArray): String {
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val digest = md.digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            sb.append(String.format(java.util.Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun isValidLiveHtml(html: String): Boolean {
        if (html.length < MIN_LIVE_HTML_BYTES) return false
        val low = html.lowercase(java.util.Locale.ROOT)
        return low.contains("<html") &&
            low.contains("</html>") &&
            low.contains("<head") &&
            low.contains("</body>") &&
            low.contains("<script") &&
            low.contains("</script>") &&
            low.contains("igris") &&
            low.contains("handlesend")
    }

    private fun verifyStoredLiveHtml(ctx: Context, f: File, expectedHash: String): Boolean {
        return try {
            if (!f.exists() || f.length() < MIN_LIVE_HTML_BYTES.toLong()) return false
            val bytes = f.readBytes()
            val text = String(bytes, Charsets.UTF_8)
            if (!isValidLiveHtml(text)) return false
            if (expectedHash.isNotBlank() && sha256Hex(bytes) != expectedHash) return false
            true
        } catch (_: Exception) {
            false
        }
    }

    fun getStartUrl(ctx: Context): String {
        val f = File(ctx.filesDir, "live_index.html")
        if (f.exists()) {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedBuild = prefs.getInt(KEY_LIVE_UI_BUILD, 0)
            val savedHash = prefs.getString(KEY_LIVE_UI_SHA256, "").orEmpty()
            val installedBuild = getInstalledBuild(ctx)
            if (installedBuild > 0 && savedBuild < installedBuild) {
                f.delete()
                prefs.edit().remove(KEY_LIVE_UI_BUILD).remove(KEY_LIVE_UI_SHA256).apply()
                return "file:///android_asset/index.html"
            }
            if (verifyStoredLiveHtml(ctx, f, savedHash)) {
                return "file://${f.absolutePath}"
            }
            // Corrupt or tampered live_index.html — drop it so built-in HUD is never shadowed
            f.delete()
            prefs.edit().remove(KEY_LIVE_UI_BUILD).remove(KEY_LIVE_UI_SHA256).apply()
        }
        return "file:///android_asset/index.html"
    }

    fun resetLiveHtml(ctx: Context): String {
        val f = File(ctx.filesDir, "live_index.html")
        if (f.exists()) f.delete()
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LIVE_UI_BUILD)
            .remove(KEY_LIVE_UI_SHA256)
            .apply()
        return "file:///android_asset/index.html"
    }

    fun updateLiveHtmlSilentIfChanged(
        ctx: Context,
        onStatus: (String) -> Unit,
        onUiReady: (String) -> Unit
    ) {
        if (!isAutoUpdateEnabled(ctx) || !isSafeToAutoUpdateNow(ctx)) return
        val tmp = File(ctx.filesDir, "live_index.html.tmp")
        val bak = File(ctx.filesDir, "live_index.html.bak")
        val out = File(ctx.filesDir, "live_index.html")
        try {
            val url = "$RAW_INDEX_URL?ts=${System.currentTimeMillis()}"
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15000
                readTimeout = 20000
                setRequestProperty("Cache-Control", "no-cache")
                setRequestProperty("User-Agent", "IgrisAndroidUpdater")
            }
            val code = conn.responseCode
            if (code == 403 || code == 429) {
                conn.disconnect()
                ctx.getSharedPreferences(AUTO_PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_AUTO_RL_UNTIL, System.currentTimeMillis() + RATE_LIMIT_BACKOFF_MS)
                    .apply()
                return
            }
            if (code !in 200..299) {
                conn.disconnect()
                return
            }
            val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            if (!isValidLiveHtml(html)) return

            val finalHtml = if (!File(ctx.filesDir, "audio").exists()) {
                html.replace(Regex("""(["'(])audio/([^"'()]+\.mp3)"""), "\$1file:///android_asset/audio/\$2")
            } else {
                html
            }
            val finalBytes = finalHtml.toByteArray(Charsets.UTF_8)
            val newHash = sha256Hex(finalBytes)
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedHash = prefs.getString(KEY_LIVE_UI_SHA256, "").orEmpty()
            if (savedHash.isNotBlank() && savedHash == newHash && out.exists()) {
                return
            }

            if (tmp.exists()) tmp.delete()
            tmp.writeBytes(finalBytes)
            val writtenHash = sha256Hex(tmp.readBytes())
            if (writtenHash != newHash || !isValidLiveHtml(String(tmp.readBytes(), Charsets.UTF_8))) {
                tmp.delete()
                return
            }

            if (bak.exists()) bak.delete()
            val hadOld = out.exists()
            if (hadOld && !out.renameTo(bak)) {
                tmp.delete()
                return
            }
            if (!tmp.renameTo(out)) {
                if (hadOld && bak.exists()) bak.renameTo(out)
                tmp.delete()
                return
            }
            if (bak.exists()) bak.delete()

            prefs.edit()
                .putInt(KEY_LIVE_UI_BUILD, getInstalledBuild(ctx))
                .putString(KEY_LIVE_UI_SHA256, newHash)
                .apply()
            onStatus("UI updated — Reload")
            onUiReady("file://${out.absolutePath}")
        } catch (_: Exception) {
            try { if (tmp.exists()) tmp.delete() } catch (_: Exception) {}
        }
    }

    fun updateLiveHtml(ctx: Context, onStatus: (String) -> Unit, onDone: (String?) -> Unit) {
        Thread {
            val tmp = File(ctx.filesDir, "live_index.html.tmp")
            val bak = File(ctx.filesDir, "live_index.html.bak")
            val out = File(ctx.filesDir, "live_index.html")
            try {
                onStatus("Downloading latest UI/JS...")
                val url = "$RAW_INDEX_URL?ts=${System.currentTimeMillis()}"
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 20000
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    onStatus("UI update failed (HTTP $code)")
                    onDone(null)
                    return@Thread
                }
                val html = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                conn.disconnect()

                if (!isValidLiveHtml(html)) {
                    onStatus("Downloaded HTML invalid — purana UI safe hai.")
                    onDone(null)
                    return@Thread
                }

                val finalHtml = if (!File(ctx.filesDir, "audio").exists()) {
                    html.replace(Regex("""(["'(])audio/([^"'()]+\.mp3)"""), "\$1file:///android_asset/audio/\$2")
                } else {
                    html
                }
                val finalBytes = finalHtml.toByteArray(Charsets.UTF_8)
                val expectedHash = sha256Hex(finalBytes)

                if (tmp.exists()) tmp.delete()
                tmp.writeBytes(finalBytes)
                val writtenHash = sha256Hex(tmp.readBytes())
                if (writtenHash != expectedHash || !isValidLiveHtml(String(tmp.readBytes(), Charsets.UTF_8))) {
                    tmp.delete()
                    onStatus("UI integrity check failed — purana UI safe hai.")
                    onDone(null)
                    return@Thread
                }

                // Atomic swap with .bak rollback so corrupt/partial write never shadows built-in HUD
                if (bak.exists()) bak.delete()
                val hadOld = out.exists()
                if (hadOld && !out.renameTo(bak)) {
                    tmp.delete()
                    onStatus("UI swap failed — purana UI safe hai.")
                    onDone(null)
                    return@Thread
                }
                if (!tmp.renameTo(out)) {
                    if (hadOld && bak.exists()) bak.renameTo(out)
                    tmp.delete()
                    onStatus("UI save failed — purana UI safe hai.")
                    onDone(null)
                    return@Thread
                }
                if (bak.exists()) bak.delete()

                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putInt(KEY_LIVE_UI_BUILD, getInstalledBuild(ctx))
                    .putString(KEY_LIVE_UI_SHA256, expectedHash)
                    .apply()
                onStatus("UI updated (${finalBytes.size / 1024} KB)! Reloading...")
                onDone("file://${out.absolutePath}")
            } catch (e: Exception) {
                try { if (tmp.exists()) tmp.delete() } catch (_: Exception) {}
                onStatus("UI update error: ${e.message ?: "unknown"}")
                onDone(null)
            }
        }.start()
    }
}
