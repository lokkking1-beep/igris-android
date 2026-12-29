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

    fun getInstalledBuild(ctx: Context): Int {
        return try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode.toInt()
            else @Suppress("DEPRECATION") pi.versionCode
        } catch (_: Exception) { 0 }
    }

    fun checkAndUpdate(ctx: Context, onStatus: (String) -> Unit) {
        Thread {
            try {
                val installed = getInstalledBuild(ctx)
                onStatus("Checking GitHub (installed #$installed)...")

            var title = ""
            var tag = ""
            var latestBuild = 0
            var apkUrl = ""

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

            // 2. Fallback: GitHub REST API (if redirect check did not return a tag)
            if (apkUrl.isBlank() || latestBuild == 0) {
                val conn = (URL(API_LATEST).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    conn.disconnect()
                    if (apkUrl.isBlank()) {
                        onStatus("GitHub check failed (HTTP $code)")
                        return@Thread
                    }
                } else {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    conn.disconnect()
                    val json = JSONObject(body)
                    title = json.optString("name", "")
                    tag = json.optString("tag_name", "")
                    val numMatch = Regex("(\\d+)").findAll("$title $tag").lastOrNull()
                    latestBuild = numMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0

                    val assets = json.optJSONArray("assets")
                    if (assets != null) {
                        for (i in 0 until assets.length()) {
                            val a = assets.getJSONObject(i)
                            val name = a.optString("name", "").lowercase()
                            if (name.endsWith(".apk")) {
                                apkUrl = a.optString("browser_download_url", "")
                                break
                            }
                        }
                    }
                }
            }
                if (apkUrl.isBlank()) {
                    onStatus("Latest release mein APK nahi mila.")
                    return@Thread
                }
                if (latestBuild > 0 && latestBuild <= installed) {
                    onStatus("Up to date! (Build #$installed)")
                    return@Thread
                }

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ctx.packageManager.canRequestPackageInstalls()) {
                    onStatus("Allow 'Install unknown apps' permission, phir dobara tap karo.")
                    val pi = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${ctx.packageName}")
                    ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                    ctx.startActivity(pi)
                    return@Thread
                }

                onStatus("Downloading Build #${if (latestBuild > 0) latestBuild else "latest"}...")
                val outDir = File(ctx.cacheDir, "updates").apply { mkdirs() }
                val outFile = File(outDir, "app-debug.apk")
                val tmpFile = File(outDir, "app-debug.apk.tmp")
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
                                val n = inp.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                downloaded += n
                                if (total > 0) {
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
                    onStatus("Download error: ${e.message ?: "network interrupted"}")
                    return@Thread
                } finally {
                    finalConn.disconnect()
                }

                val minApkBytes = 20L * 1024L * 1024L
                if (downloaded < minApkBytes) {
                    tmpFile.delete()
                    onStatus("Download failed: APK too small (${downloaded / (1024 * 1024)} MB)")
                    return@Thread
                }
                if (total > 0L && downloaded != total) {
                    tmpFile.delete()
                    onStatus("Download incomplete (${downloaded / (1024 * 1024)}/${total / (1024 * 1024)} MB)")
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

                onStatus("Opening installer...")
                val apkUri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", outFile)
                val installIntent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(apkUri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(installIntent)
                onStatus("Tap 'Update' on Android popup!")
            } catch (e: Exception) {
                onStatus("Update error: ${e.message ?: "unknown"}")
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
