package com.igris.assistant

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Native Kotlin AccessibilityService for IGRIS.
 * Lets IGRIS read visible screen text, tap matching buttons, and run Home/Back actions
 * safely on Android — keeps working even when another app is in the foreground.
 */
class IgrisAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: IgrisAccessibilityService? = null

        @Volatile
        var stopRequested: Boolean = false
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkgName = event?.packageName?.toString() ?: return
        if (IgrisReflexRouter.isBlockedPackage(pkgName)) {
            IgrisReplyOverlayService.hide(this)
            return
        }
        val isOverlayOrIme = pkgName == packageName ||
            pkgName == "com.android.systemui" ||
            pkgName.contains("inputmethod") ||
            pkgName.contains("keyboard") ||
            pkgName.contains("gboard")
        if (pkgName in IgrisReplyOverlayService.CHAT_PACKAGES) {
            if (!IgrisReplyOverlayService.isShowing && !IgrisReplyOverlayService.dismissedForApp) {
                IgrisReplyOverlayService.show(this)
            }
        } else if (!isOverlayOrIme) {
            IgrisReplyOverlayService.dismissedForApp = false
            if (IgrisReplyOverlayService.isShowing) {
                IgrisReplyOverlayService.hide(this)
            }
        }

        // Phase 1: YouTube Auto Skip Ad Helper (1.5s debounce)
        if (pkgName == "com.google.android.youtube") {
            val now = System.currentTimeMillis()
            if (now - lastSkipMs > 1500L) {
                val root = rootInActiveWindow ?: return
                val skipLabels = listOf("Skip", "Skip ad", "Skip ads", "Skip Ad")
                for (lbl in skipLabels) {
                    val nodes = root.findAccessibilityNodeInfosByText(lbl)
                    for (n in nodes) {
                        val t = n.text?.toString()?.trim() ?: ""
                        if (t.equals(lbl, ignoreCase = true) || t.startsWith("Skip", ignoreCase = true)) {
                            if (clickNodeOrParent(n)) {
                                lastSkipMs = now
                                return
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun isReady(): Boolean = rootInActiveWindow != null

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun openRecents(): Boolean = performGlobalAction(GLOBAL_ACTION_RECENTS)

    fun clickByText(target: String): Boolean {
        if (stopRequested) return false
        val root = rootInActiveWindow ?: return false
        val matches = root.findAccessibilityNodeInfosByText(target)
        for (node in matches) {
            if (clickNodeOrParent(node)) return true
        }
        return false
    }

    fun readScreenTexts(maxItems: Int = 30): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = mutableListOf<String>()
        collectText(root, out, maxItems)
        return out
    }

    private fun collectText(node: AccessibilityNodeInfo?, out: MutableList<String>, maxItems: Int) {
        if (node == null || out.size >= maxItems) return
        val txt = node.text?.toString()?.trim()
        if (!txt.isNullOrEmpty()) out.add(txt)
        for (i in 0 until node.childCount) {
            collectText(node.getChild(i), out, maxItems)
        }
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var cur = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = cur.parent
            depth++
        }
        return false
    }

    private var lastSkipMs = 0L

    fun getCurrentMapsDestination(): String? {
        val root = rootInActiveWindow ?: return null
        if (root.packageName?.toString() != "com.google.android.apps.maps") return null
        val texts = readScreenTexts(20)
        return texts.firstOrNull { it.length in 3..60 && !it.equals("Search here", true) && !it.equals("Maps", true) }
    }

    // Phase 2-ready: compact screen tree JSON (blocks bank/UPI & skips passwords)
    fun dumpCompactTreeJson(maxNodes: Int = 40): String {
        val root = rootInActiveWindow ?: return "[]"
        val pkgName = root.packageName?.toString() ?: ""
        if (IgrisReflexRouter.isBlockedPackage(pkgName)) {
            return "{\"blocked\":true,\"pkg\":\"$pkgName\"}"
        }
        val arr = org.json.JSONArray()
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null || arr.length() >= maxNodes) return
            if (!node.isPassword) {
                val txt = node.text?.toString()?.trim() ?: ""
                val desc = node.contentDescription?.toString()?.trim() ?: ""
                if (node.isClickable || node.isEditable || txt.isNotEmpty() || desc.isNotEmpty()) {
                    val r = android.graphics.Rect()
                    node.getBoundsInScreen(r)
                    val obj = org.json.JSONObject()
                    if (txt.isNotEmpty()) obj.put("t", txt.take(40))
                    if (desc.isNotEmpty()) obj.put("d", desc.take(40))
                    if (node.isClickable) obj.put("c", true)
                    if (node.isEditable) obj.put("e", true)
                    obj.put("b", "${r.left},${r.top},${r.right},${r.bottom}")
                    arr.put(obj)
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i))
        }
        walk(root)
        return arr.toString()
    }


    fun readLastChatMessages(limit: Int = 8): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val pkgName = root.packageName?.toString() ?: ""
        if (IgrisReflexRouter.isBlockedPackage(pkgName)) return emptyList()
        val out = mutableListOf<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || n.isPassword) return
            val t = n.text?.toString()?.trim() ?: ""
            if (t.length in 2..200) out.add(t)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return out.takeLast(limit)
    }

    fun fillChatInput(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val pkgName = root.packageName?.toString() ?: ""
        if (IgrisReflexRouter.isBlockedPackage(pkgName)) return false
        fun findEdit(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isEditable && !n.isPassword) return n
            for (i in 0 until n.childCount) {
                val f = findEdit(n.getChild(i))
                if (f != null) return f
            }
            return null
        }
        val box = findEdit(root) ?: return false
        val args = android.os.Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return box.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    /**
     * Captures a fresh screenshot on Android 11+ (API 30+) without MediaProjection prompts.
     * Callback is invoked on the main executor with a software ARGB_8888 Bitmap or null on failure.
     */
    fun captureScreenBitmap(onResult: (android.graphics.Bitmap?) -> Unit) {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        try {
            takeScreenshot(
                android.view.Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hw: android.graphics.Bitmap? = null
                        val out: android.graphics.Bitmap? = try {
                            val hb = screenshot.hardwareBuffer
                            val cs = screenshot.colorSpace
                            hw = android.graphics.Bitmap.wrapHardwareBuffer(hb, cs)
                            val copy = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                            hb.close()
                            copy
                        } catch (_: Exception) {
                            null
                        } finally {
                            try { hw?.recycle() } catch (_: Exception) {}
                        }
                        onResult(out)
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(null)
                    }
                }
            )
        } catch (_: Exception) {
            onResult(null)
        }
    }

}
