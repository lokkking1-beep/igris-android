package com.igris.assistant

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class ChessOverlayService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_SHOW_ARROW = "com.igris.assistant.CHESS_SHOW_ARROW"
        const val ACTION_CLEAR = "com.igris.assistant.CHESS_CLEAR"
        const val ACTION_STOP = "com.igris.assistant.CHESS_STOP"
        const val ACTION_REQUEST_SNAP = "com.igris.assistant.CHESS_REQUEST_SNAP"

        fun start(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) {
                val i = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + ctx.packageName)
                )
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
                return
            }
            ctx.startService(Intent(ctx, ChessOverlayService::class.java))
        }
    }

    private lateinit var wm: WindowManager
    private var arrowView: ArrowCanvasView? = null
    private var barView: View? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var fromUci = ""
    private var replyUci = ""
    private var altUci = ""
    private var caption = ""
    private var planText = ""
    private var altPlanText = ""
    private var showingAlt = false
    private var demoIdx = 0

    private var boardLeft = 0.0f
    private var boardTop = 0.320f
    private var boardSize = 1.0f

    private data class CoachInfo(
        val alt: String,
        val plan: String,
        val altPlan: String,
        val defaultReply: String
    )

    private val openingMap = mapOf(
        "e2e4" to CoachInfo(
            "d2d4",
            "Center par control karo aur bishop wa queen ka rasta kholo.",
            "Agar e4 nahi khelna, toh d4 se solid Queen's Gambit style control lo.",
            "e7e5"
        ),
        "d2d4" to CoachInfo(
            "g1f3",
            "Strong center pawn aur d5 ko challenge karo.",
            "Knight f3 se flexible development karke center prepare karo.",
            "d7d5"
        ),
        "g1f3" to CoachInfo(
            "b1c3",
            "Knight ko center square par develop karo aur kingside castling ki tayari karo.",
            "Nc3 se e4/d5 dono squares control honge.",
            "d7d5"
        ),
        "f1c4" to CoachInfo(
            "f1b5",
            "Bishop f7 weak square ko target karta hai; jaldi castle karo.",
            "Bb5 (Ruy Lopez) se c6 knight par pressure banao.",
            "g8f6"
        ),
        "b1c3" to CoachInfo(
            "g1f3",
            "Center e4/d5 support karo aur piece development tezi se karo.",
            "Nf3 safer aur classical development deta hai.",
            "g8f6"
        ),
        "c2c4" to CoachInfo(
            "e2e4",
            "English Opening: d5 square par flank control lo.",
            "e4 se sidha center capture karo.",
            "e7e5"
        )
    )

    private fun buildCoachInfo(move: String, reply: String, customAlt: String, customPlan: String): CoachInfo {
        val m = openingMap[move.lowercase()]
        val finalAlt = when {
            customAlt.length >= 4 -> customAlt
            m != null -> m.alt
            move.startsWith("e") -> "d2d4"
            move.startsWith("d") -> "g1f3"
            else -> "g1f3"
        }
        val finalPlan = when {
            customPlan.isNotBlank() -> customPlan
            m != null -> m.plan
            else -> "Center control rakho, pieces active karo aur king safe (castle) rakho."
        }
        val finalAltPlan = m?.altPlan ?: "Ye alternative move bhi solid development aur safe position deta hai."
        val finalReply = if (reply.length >= 4) reply else (m?.defaultReply ?: "")
        return CoachInfo(finalAlt, finalPlan, finalAltPlan, finalReply)
    }

    private fun fmtMove(uci: String): String {
        if (uci.length < 4) return uci
        return "${uci.substring(0, 2)} to ${uci.substring(2, 4)}"
    }

    private fun speakCoach() {
        if (!ttsReady) return
        val activeMove = if (showingAlt && altUci.length >= 4) altUci else fromUci
        if (activeMove.length < 4) return
        val activePlan = if (showingAlt) altPlanText else planText
        val msg = buildString {
            if (showingAlt) {
                append("Doosri chal: ${fmtMove(activeMove)}. ")
            } else {
                append("Best chal: ${fmtMove(activeMove)}. ")
            }
            if (replyUci.length >= 4 && !showingAlt) {
                append("Agli chal opponent ki ${fmtMove(replyUci)} ho sakti hai. ")
            }
            append("Plan: $activePlan ")
            if (!showingAlt && altUci.length >= 4) {
                append("Agar ye nahi khelna, toh Alt button dabao—${fmtMove(altUci)} bhi accha option hai.")
            }
        }
        try {
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "igris_chess_coach")
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            try {
                val res = tts?.setLanguage(Locale("hi", "IN"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.US
                }
                tts?.setSpeechRate(1.02f)
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
        addArrowLayer()
        addControlBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_ARROW -> {
                val m = intent.getStringExtra("fromUci") ?: ""
                val r = intent.getStringExtra("replyUci") ?: ""
                val a = intent.getStringExtra("altUci") ?: ""
                val cap = intent.getStringExtra("caption") ?: ""
                val pl = intent.getStringExtra("plan") ?: ""
                applyMove(m, r, a, cap, pl, speakNow = true)
            }
            ACTION_CLEAR -> clearBoard()
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun applyMove(
        move: String,
        reply: String,
        customAlt: String,
        customCap: String,
        customPlan: String,
        speakNow: Boolean
    ) {
        fromUci = move
        val info = buildCoachInfo(move, reply, customAlt, customPlan)
        replyUci = info.defaultReply
        altUci = info.alt
        planText = info.plan
        altPlanText = info.altPlan
        showingAlt = false
        caption = if (customCap.isNotBlank()) customCap else "Best: $move | Next: $replyUci"
        arrowView?.invalidate()
        if (speakNow) speakCoach()
    }

    private fun clearBoard() {
        fromUci = ""
        replyUci = ""
        altUci = ""
        caption = ""
        planText = ""
        altPlanText = ""
        showingAlt = false
        arrowView?.invalidate()
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun addArrowLayer() {
        arrowView = ArrowCanvasView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        try { wm.addView(arrowView, lp) } catch (_: Exception) {}
    }

    private fun addControlBar() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12, 10, 12, 10)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E607111F"))
                cornerRadius = 36f
                setStroke(2, Color.parseColor("#8000E5FF"))
            }
        }

        fun mkBtn(txt: String, bg: String, onClick: () -> Unit): Button =
            Button(this).apply {
                text = txt
                setTextColor(Color.WHITE)
                textSize = 11f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(18, 6, 18, 6)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bg))
                    cornerRadius = 24f
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(5, 0, 5, 0) }
                setOnClickListener { onClick() }
            }

        row.addView(mkBtn("Snap", "#00838F") {
            sendBroadcast(Intent(ACTION_REQUEST_SNAP).setPackage(packageName))
        })

        row.addView(mkBtn("Alt", "#5E35B1") {
            if (altUci.length >= 4) {
                showingAlt = !showingAlt
                arrowView?.invalidate()
                speakCoach()
            }
        })

        row.addView(mkBtn("Speak", "#0277BD") {
            speakCoach()
        })

        row.addView(mkBtn("Demo", "#EF6C00") {
            val demos = listOf(
                Triple("e2e4", "e7e5", "King's Pawn"),
                Triple("d2d4", "d7d5", "Queen's Pawn"),
                Triple("g1f3", "g8f6", "Knight Dev")
            )
            val d = demos[demoIdx % demos.size]
            demoIdx++
            applyMove(d.first, d.second, "", "${d.third}: ${d.first} | Next: ${d.second}", "", speakNow = true)
        })

        row.addView(mkBtn("Clr", "#37474F") {
            clearBoard()
        })

        row.addView(mkBtn("X", "#C62828") {
            stopSelf()
        })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 140
        }

        // Smooth drag vertically
        var initY = 0
        var touchY = 0f
        row.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { initY = lp.y; touchY = ev.rawY; false }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = (initY + (ev.rawY - touchY)).toInt().coerceAtLeast(40)
                    try { wm.updateViewLayout(row, lp) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }

        barView = row
        try { wm.addView(barView, lp) } catch (_: Exception) { stopSelf() }
    }

    override fun onDestroy() {
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { arrowView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { barView?.let { wm.removeView(it) } } catch (_: Exception) {}
        super.onDestroy()
    }

    inner class ArrowCanvasView(ctx: Context) : View(ctx) {
        private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC00E676")
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
        }
        private val greenFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4400E676")
            style = Paint.Style.FILL
        }
        private val cyanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CC00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 9f
            strokeCap = Paint.Cap.ROUND
        }
        private val cyanFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4400E5FF")
            style = Paint.Style.FILL
        }
        private val orangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CCFF9800")
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        private val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFD54F")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E007111F")
            style = Paint.Style.FILL
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 31f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B3F5FF")
            textSize = 24f
            textAlign = Paint.Align.CENTER
        }
        private val headPath = Path()

        private fun uciCenter(sq: String, bx: Float, by: Float, sqSz: Float): PointF? {
            if (sq.length < 2) return null
            val col = "abcdefgh".indexOf(sq[0].lowercaseChar())
            val rank = sq[1].digitToIntOrNull() ?: return null
            if (col !in 0..7 || rank !in 1..8) return null
            val row = 8 - rank
            return PointF(bx + (col + 0.5f) * sqSz, by + (row + 0.5f) * sqSz)
        }

        private fun drawArrow(canvas: Canvas, uci: String, bx: Float, by: Float, sqSz: Float, lineP: Paint, fillP: Paint) {
            if (uci.length < 4) return
            val a = uciCenter(uci.substring(0, 2), bx, by, sqSz) ?: return
            val b = uciCenter(uci.substring(2, 4), bx, by, sqSz) ?: return
            canvas.drawCircle(a.x, a.y, sqSz * 0.34f, goldPaint)
            canvas.drawCircle(b.x, b.y, sqSz * 0.42f, fillP)
            canvas.drawCircle(b.x, b.y, sqSz * 0.42f, lineP)
            canvas.drawLine(a.x, a.y, b.x, b.y, lineP)

            val ang = atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
            val headLen = sqSz * 0.30f
            headPath.reset()
            headPath.moveTo(b.x, b.y)
            headPath.lineTo(
                (b.x - headLen * cos(ang - 0.45)).toFloat(),
                (b.y - headLen * sin(ang - 0.45)).toFloat()
            )
            headPath.lineTo(
                (b.x - headLen * cos(ang + 0.45)).toFloat(),
                (b.y - headLen * sin(ang + 0.45)).toFloat()
            )
            headPath.close()
            val prevStyle = lineP.style
            lineP.style = Paint.Style.FILL
            canvas.drawPath(headPath, lineP)
            lineP.style = prevStyle
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (fromUci.length < 4 && caption.isEmpty()) return
            val w = width.toFloat()
            val h = height.toFloat()
            val bSz = w * boardSize
            val bx = w * boardLeft
            val by = h * boardTop
            val sqSz = bSz / 8f

            if (replyUci.length >= 4 && !showingAlt) {
                val rp = uciCenter(replyUci.substring(2, 4), bx, by, sqSz)
                if (rp != null) canvas.drawCircle(rp.x, rp.y, sqSz * 0.40f, orangePaint)
            }

            if (showingAlt && altUci.length >= 4) {
                drawArrow(canvas, altUci, bx, by, sqSz, cyanPaint, cyanFill)
            } else {
                drawArrow(canvas, fromUci, bx, by, sqSz, greenPaint, greenFill)
            }

            val line1 = if (showingAlt) {
                "ALT: $altUci  (tap Alt for Best: $fromUci)"
            } else {
                caption.ifBlank { "Best: $fromUci | Next: $replyUci | Alt: $altUci" }
            }
            val line2 = if (showingAlt) altPlanText else planText
            val py = (by - 235f).coerceAtLeast(180f)
            val rect = RectF(24f, py - 48f, w - 24f, py + 44f)
            canvas.drawRoundRect(rect, 24f, 24f, pillBg)
            canvas.drawRoundRect(rect, 24f, 24f, goldPaint)
            canvas.drawText(line1.take(48), w / 2f, py - 8f, titlePaint)
            if (line2.isNotBlank()) {
                canvas.drawText(line2.take(62), w / 2f, py + 26f, subPaint)
            }
        }
    }
}
