package com.igris.assistant

import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class IgrisReplyOverlayService : Service() {

    companion object {
        const val ACTION_SHOW = "com.igris.assistant.REPLY_SHOW"
        const val ACTION_HIDE = "com.igris.assistant.REPLY_HIDE"
        const val PREFS_KEY = "igris_ai_prefs"
        const val KEY_GROQ = "groq_api_key"
        @Volatile var isShowing = false
        @Volatile var dismissedForApp = false

        val CHAT_PACKAGES = setOf(
            "com.whatsapp",
            "com.whatsapp.w4b",
            "com.instagram.android",
            "org.telegram.messenger",
            "com.twitter.android"
        )

        fun show(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) return
            try {
                ctx.startService(Intent(ctx, IgrisReplyOverlayService::class.java).apply { action = ACTION_SHOW })
            } catch (_: Exception) {}
        }

        fun hide(ctx: Context) {
            try {
                ctx.startService(Intent(ctx, IgrisReplyOverlayService::class.java).apply { action = ACTION_HIDE })
            } catch (_: Exception) {}
        }
    }

    private lateinit var wm: WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var pillView: View? = null
    private var panelView: View? = null
    private var outTv: TextView? = null
    private var lastDraft = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        showPill()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> stopSelf()
            ACTION_SHOW -> if (pillView == null) showPill()
        }
        return START_NOT_STICKY
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun showPill() {
        val btn = Button(this).apply {
            text = "Draft"
            setTextColor(Color.parseColor("#04121A"))
            textSize = 11f
            isAllCaps = false
            setPadding(26, 8, 26, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E600E5FF"))
                cornerRadius = 40f
                setStroke(2, Color.WHITE)
            }
            setOnClickListener { togglePanel() }
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = 16
            y = 120
        }
        var initY = 0
        var touchY = 0f
        btn.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { initY = lp.y; touchY = ev.rawY; false }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = (initY + (ev.rawY - touchY)).toInt()
                    try { wm.updateViewLayout(btn, lp) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }
        btn.setOnLongClickListener { dismissedForApp = true; stopSelf(); true }
        pillView = btn
        isShowing = true
        try { wm.addView(btn, lp) } catch (_: Exception) { isShowing = false }
    }

    private fun togglePanel() {
        if (panelView != null) {
            removePanel()
            return
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 18, 22, 18)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2071321"))
                cornerRadius = 28f
                setStroke(2, Color.parseColor("#AA00E5FF"))
            }
        }

        val header = TextView(this).apply {
            text = "IGRIS // DRAFT REPLY (manual send)"
            setTextColor(Color.parseColor("#00E5FF"))
            textSize = 11f
            setPadding(0, 0, 0, 10)
        }
        box.addView(header)

        val tones = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("Warmer", "Shorter", "Neutral", "Sympathetic").forEach { tone ->
            val b = Button(this).apply {
                text = tone
                setTextColor(Color.WHITE)
                textSize = 10f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(12, 6, 12, 6)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#10324A"))
                    cornerRadius = 18f
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(3, 0, 3, 8)
                }
                setOnClickListener { generateDraft(tone) }
            }
            tones.addView(b)
        }
        box.addView(tones)

        val out = TextView(this).apply {
            text = "Tone choose karo — pichhle 8 messages padh kar draft banega."
            setTextColor(Color.parseColor("#E0F7FA"))
            textSize = 12f
            setPadding(12, 12, 12, 12)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#040C16"))
                cornerRadius = 16f
            }
        }
        outTv = out
        box.addView(out)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 10, 0, 0)
        }
        fun mkBtn(txt: String, bg: String, onClick: () -> Unit): Button = Button(this).apply {
            text = txt
            setTextColor(Color.WHITE)
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bg))
                cornerRadius = 18f
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4, 0, 4, 0)
            }
            setOnClickListener { onClick() }
        }

        actions.addView(mkBtn("Copy", "#00838F") {
            if (lastDraft.isNotBlank()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("igris_draft", lastDraft))
                outTv?.text = "Copied! Paste & send khud karo.\n\n$lastDraft"
            }
        })
        actions.addView(mkBtn("Fill", "#5E35B1") {
            if (lastDraft.isNotBlank()) {
                val ok = IgrisAccessibilityService.instance?.fillChatInput(lastDraft) ?: false
                outTv?.text = if (ok) "Filled! Send button khud dabao." else "Input box nahi mila — Copy use karo."
            }
        })
        actions.addView(mkBtn("Hide", "#C62828") { dismissedForApp = true; removePanel(); stopSelf() })
        box.addView(actions)

        val lp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.92).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }
        panelView = box
        try { wm.addView(box, lp) } catch (_: Exception) {}
    }

    private fun generateDraft(tone: String) {
        val a11y = IgrisAccessibilityService.instance
        if (a11y == null) {
            outTv?.text = "Accessibility ON nahi hai."
            return
        }
        val key = getSharedPreferences(PREFS_KEY, Context.MODE_PRIVATE).getString(KEY_GROQ, "") ?: ""
        if (key.isBlank()) {
            outTv?.text = "Groq API key missing hai — pehle app mein save karo."
            return
        }
        val msgs = a11y.readLastChatMessages(8)
        if (msgs.isEmpty()) {
            outTv?.text = "Chat messages read nahi hue."
            return
        }
        outTv?.text = "$tone draft bana raha hoon..."
        Thread {
            val draft = callGroqDraft(key, tone, msgs.joinToString("\n"))
            handler.post {
                if (draft.isNotBlank()) {
                    lastDraft = draft
                    outTv?.text = draft
                } else {
                    outTv?.text = "Draft generate nahi ho paya (network/key check karo)."
                }
            }
        }.start()
    }

    private fun callGroqDraft(apiKey: String, tone: String, context: String): String {
        return try {
            val payload = JSONObject().apply {
                put("model", "openai/gpt-oss-120b")
                put("temperature", 0.5)
                put("max_tokens", 120)
                put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put(
                        "content",
                        "Write ONE short, natural chat reply in the same language/style as the conversation (Hinglish/Hindi/English). Tone: $tone. Output only the reply text, no quotes."
                    ))
                    .put(JSONObject().put("role", "user").put("content", "Recent messages:\n$context"))
                )
            }
            val conn = (URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 9000
                readTimeout = 10000
                doOutput = true
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "application/json")
            }
            OutputStreamWriter(conn.outputStream).use { it.write(payload.toString()) }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()
            JSONObject(body).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun removePanel() {
        try { panelView?.let { wm.removeView(it) } } catch (_: Exception) {}
        panelView = null
    }

    override fun onDestroy() {
        removePanel()
        try { pillView?.let { wm.removeView(it) } } catch (_: Exception) {}
        pillView = null
        isShowing = false
        super.onDestroy()
    }
}
