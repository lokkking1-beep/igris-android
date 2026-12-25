package com.igris.assistant

import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

object IgrisUiOperator {

    @Volatile private var running = false

    fun stop() {
        running = false
        IgrisAccessibilityService.stopRequested = true
    }

    fun runTask(
        ctx: Context,
        goal: String,
        groqApiKey: String,
        maxSteps: Int = 8,
        onDone: (String) -> Unit = {}
    ) {
        if (running) {
            onDone("Operator pehle se chal raha hai.")
            return
        }
        if (groqApiKey.isBlank()) {
            onDone("Groq API key missing hai — pehle Settings mein save karo.")
            return
        }
        val a11y = IgrisAccessibilityService.instance
        if (a11y == null) {
            onDone("Accessibility service on nahi hai.")
            return
        }

        running = true
        IgrisAccessibilityService.stopRequested = false
        IgrisOperatorOverlayService.show(ctx, "Starting: ${goal.take(36)}")
        IgrisReflexRouter.vibrate(ctx, 40L)

        Thread {
            var summary = "Task finished."
            try {
                for (step in 1..maxSteps) {
                    if (!running || IgrisAccessibilityService.stopRequested) {
                        summary = "Stopped by user."
                        break
                    }
                    val tree = a11y.dumpCompactTreeJson(40)
                    if (tree.contains("\"blocked\":true")) {
                        summary = "Blocked: Bank/UPI app protected."
                        break
                    }
                    IgrisOperatorOverlayService.show(ctx, "Step $step/$maxSteps: Screen padh raha hoon...")
                    val decision = askGroqAction(groqApiKey, goal, tree, step)
                    if (decision == null) {
                        summary = "AI action decide nahi ho paya."
                        break
                    }

                    val action = decision.optString("action", "DONE").uppercase()
                    val target = decision.optString("target", "")
                    val text = decision.optString("text", "")
                    val reason = decision.optString("reason", action)
                    IgrisOperatorOverlayService.show(ctx, "Step $step: $action $target — ${reason.take(32)}")

                    when (action) {
                        "TAP" -> {
                            if (target.isNotBlank() && IgrisReflexRouter.needsConfirmation(target)) {
                                summary = "Stopped for safety: '$target' needs manual tap."
                                break
                            }
                            if (target.isNotBlank()) a11y.clickByText(target)
                        }
                        "TYPE" -> typeIntoFocusedOrFirst(a11y, text)
                        "SCROLL" -> performScrollUp(a11y)
                        "BACK" -> a11y.goBack()
                        "HOME" -> a11y.goHome()
                        "DONE" -> {
                            summary = reason.ifBlank { "Done!" }
                            break
                        }
                    }
                    Thread.sleep(1150L)
                }
            } catch (e: Exception) {
                summary = "Error: ${e.message ?: "unknown"}"
            } finally {
                running = false
                IgrisOperatorOverlayService.hide(ctx)
                IgrisReflexRouter.vibrate(ctx, 55L)
                onDone(summary)
            }
        }.start()
    }

    private fun performScrollUp(a11y: IgrisAccessibilityService) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        try {
            val dm = a11y.resources.displayMetrics
            val x = dm.widthPixels * 0.5f
            val y1 = dm.heightPixels * 0.72f
            val y2 = dm.heightPixels * 0.28f
            val path = Path().apply { moveTo(x, y1); lineTo(x, y2) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            a11y.dispatchGesture(gesture, null, null)
        } catch (_: Exception) {}
    }

    private fun typeIntoFocusedOrFirst(a11y: IgrisAccessibilityService, text: String): Boolean {
        val root = a11y.rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val node = if (focused != null && focused.isEditable && !focused.isPassword) focused else findEditable(root)
        if (node == null || node.isPassword) return false
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && !node.isPassword) return node
        for (i in 0 until node.childCount) {
            val found = findEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun askGroqAction(apiKey: String, goal: String, treeJson: String, step: Int): JSONObject? {
        return try {
            val sys = """
                You are an Android UI operator. Return ONLY a single JSON object (no markdown):
                {"action":"TAP|TYPE|SCROLL|BACK|HOME|DONE","target":"button text","text":"text to type","reason":"short hinglish"}
                Never perform payments, banking, or deletions. If goal is complete, return action DONE.
            """.trimIndent()
            val payload = JSONObject().apply {
                put("model", "openai/gpt-oss-120b")
                put("temperature", 0.1)
                put("max_tokens", 160)
                put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", sys))
                    .put(JSONObject().put("role", "user").put("content", "Goal: $goal\nStep: $step\nScreen: $treeJson"))
                )
            }
            val conn = (URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10000
                readTimeout = 12000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            val content = JSONObject(body)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
            val start = content.indexOf('{')
            val end = content.lastIndexOf('}')
            if (start >= 0 && end > start) JSONObject(content.substring(start, end + 1)) else null
        } catch (_: Exception) {
            null
        }
    }
}
