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
        // Events can be logged or monitored here for future state verification.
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
}
