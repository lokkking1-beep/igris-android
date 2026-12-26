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
                val loc = rConn.getHeaderField("Location") ?: ""
                rConn.disconnect()
                if (loc.contains("/tag/")) {
                    tag = loc.substringAfter("/tag/").substringBefore("?").trim()
                    title = tag
                    val nm = Regex("(\\d+)").findAll(tag).lastOrNull()
                    latestBuild = nm?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    apkUrl = "https://github.com/lokkking1-beep/igris-android/releases/latest/download/app-debug.apk"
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
                val outFile = File(outDir, "igris-latest.apk")
                if (outFile.exists()) outFile.delete()

                var curUrl = apkUrl
                var dlConn: HttpURLConnection? = null
                for (hop in 0..5) {
                    val c = (URL(curUrl).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 20000
                        readTimeout = 30000
                        setRequestProperty("User-Agent", "IgrisAndroidUpdater")
                    }
                    val rc = c.responseCode
                    if (rc in 300..399) {
                        val loc = c.getHeaderField("Location") ?: break
                        c.disconnect()
                        curUrl = loc
                        continue
                    }
                    dlConn = c
                    break
                }
                val finalConn = dlConn ?: throw RuntimeException("Redirect failed")
                val total = finalConn.contentLengthLong
                var downloaded = 0L
                var lastPct = -1
                finalConn.inputStream.use { inp ->
                    FileOutputStream(outFile).use { out ->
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
                finalConn.disconnect()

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

    fun getStartUrl(ctx: Context): String {
        val f = File(ctx.filesDir, "live_index.html")
        return if (f.exists() && f.length() > 50_000L) "file://${f.absolutePath}"
        else "file:///android_asset/index.html"
    }

    fun resetLiveHtml(ctx: Context): String {
        val f = File(ctx.filesDir, "live_index.html")
        if (f.exists()) f.delete()
        return "file:///android_asset/index.html"
    }

    fun updateLiveHtml(ctx: Context, onStatus: (String) -> Unit, onDone: (String?) -> Unit) {
        Thread {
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

                val low = html.lowercase()
                if (html.length < 50_000 || !low.contains("<html") || !low.contains("</html>")) {
                    onStatus("Downloaded HTML invalid — purana UI safe hai.")
                    onDone(null)
                    return@Thread
                }

                val tmp = File(ctx.filesDir, "live_index.html.tmp")
                val out = File(ctx.filesDir, "live_index.html")
                tmp.writeText(html, Charsets.UTF_8)
                if (out.exists()) out.delete()
                tmp.renameTo(out)
                onStatus("UI updated (${html.length / 1024} KB)! Reloading...")
                onDone("file://${out.absolutePath}")
            } catch (e: Exception) {
                onStatus("UI update error: ${e.message ?: "unknown"}")
                onDone(null)
            }
        }.start()
    }
}
