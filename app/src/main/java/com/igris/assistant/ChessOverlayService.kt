package com.igris.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/**
 * Fair-play-safe visual Chess Coach Overlay.
 * STRICT: Visual arrows, eval/tactic pills, hanging-piece alerts & voice hints ONLY.
 * Zero auto-click / zero auto-play tap automation.
 */
class ChessOverlayService : Service(), TextToSpeech.OnInitListener {

    companion object {
        const val ACTION_SHOW_ARROW = "com.igris.assistant.CHESS_SHOW_ARROW"
        const val ACTION_ANALYZE_FEN = "com.igris.assistant.CHESS_ANALYZE_FEN"
        const val ACTION_VOICE_HINT = "com.igris.assistant.CHESS_VOICE_HINT"
        const val ACTION_CLEAR = "com.igris.assistant.CHESS_CLEAR"
        const val ACTION_STOP = "com.igris.assistant.CHESS_STOP"
        const val ACTION_REQUEST_SNAP = "com.igris.assistant.CHESS_REQUEST_SNAP"
        private const val FGS_CHANNEL_ID = "igris_chess_overlay"
        private const val FGS_NOTIF_ID = 4421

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
            val svc = Intent(ctx, ChessOverlayService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ContextCompat.startForegroundService(ctx, svc)
                } else {
                    ctx.startService(svc)
                }
            } catch (_: Exception) {}
        }

        /** Requires 2 consecutive matching normalized FEN frames to ignore mid-animation captures. */
        class FrameStabilityGuard {
            private var pendingKey = ""
            private var streak = 0
            private var lastAccepted = ""

            fun accept(fen: String, force: Boolean = false): Boolean {
                val norm = fen.trim().split(Regex("\\s+")).take(2).joinToString(" ")
                if (norm.isBlank()) return false
                if (force) {
                    pendingKey = norm
                    streak = 2
                    lastAccepted = norm
                    return true
                }
                if (norm == pendingKey) {
                    streak++
                } else {
                    pendingKey = norm
                    streak = 1
                }
                if (streak >= 2 && norm != lastAccepted) {
                    lastAccepted = norm
                    return true
                }
                return false
            }

            fun reset() {
                pendingKey = ""
                streak = 0
                lastAccepted = ""
            }
        }
    }

    private lateinit var wm: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var arrowView: ArrowCanvasView? = null
    private var barView: View? = null
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    @Volatile private var voiceHintsEnabled = true
    @Volatile private var paused = false
    @Volatile private var flipped = false
    @Volatile private var scanning = false
    private var snapReceiverRegistered = false

    private val snapReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_REQUEST_SNAP) {
                scanLiveBoard()
            }
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            try { android.widget.Toast.makeText(applicationContext, msg, android.widget.Toast.LENGTH_SHORT).show() } catch (_: Exception) {}
        }
    }

    private fun scanLiveBoard() {
        if (scanning) return
        val acc = IgrisAccessibilityService.instance
        if (acc == null) {
            caption = "Accessibility ON karo live Scan ke liye"
            planText = "Settings → Accessibility → IGRIS enable karo"
            arrowView?.invalidate()
            showToast("Accessibility ON karo live Scan ke liye")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            caption = "Live Scan requires Android 11+"
            planText = ""
            arrowView?.invalidate()
            showToast("Live Scan Android 11+ par available hai")
            return
        }
        scanning = true
        val prevVis = arrowView?.visibility ?: View.VISIBLE
        // Temporarily hide our own arrows so they never obscure pieces during capture
        arrowView?.visibility = View.INVISIBLE
        mainHandler.postDelayed({
            acc.captureScreenBitmap { rawBmp ->
                arrowView?.visibility = prevVis
                if (rawBmp == null) {
                    scanning = false
                    caption = "Screen capture fail hua — phir Scan dabao"
                    planText = ""
                    arrowView?.invalidate()
                    showToast("Screen capture fail hua — Accessibility check karo")
                    return@captureScreenBitmap
                }
                caption = "Reading board (${if (flipped) "Black" else "White"} to move)..."
                planText = "Gemini Vision FEN scan chal raha hai..."
                arrowView?.invalidate()
                Thread {
                    var cropBmp: android.graphics.Bitmap? = null
                    try {
                        cropBmp = ChessVisionReader.cropBoardBitmap(rawBmp, boardLeft, boardTop, boardSize)
                        if (!ChessVisionReader.looksLikeChessboard(cropBmp)) {
                            val msg = "Board clear nahi dikha — Classic/Neo theme try karo"
                            mainHandler.post {
                                caption = msg
                                planText = ""
                                arrowView?.invalidate()
                                showToast(msg)
                            }
                            return@Thread
                        }
                        val read = ChessVisionReader.readFenWithGemini(applicationContext, cropBmp, flipped)
                        mainHandler.post {
                            if (read.ok && read.fen.isNotBlank()) {
                                analyzeFenAsync(read.fen, force = true)
                            } else {
                                val errMsg = read.error.ifBlank { "Board clear nahi dikha — Classic/Neo theme try karo" }
                                caption = errMsg
                                planText = ""
                                arrowView?.invalidate()
                                showToast(errMsg)
                            }
                        }
                    } finally {
                        scanning = false
                        try { if (cropBmp != null && cropBmp !== rawBmp) cropBmp.recycle() } catch (_: Exception) {}
                        try { rawBmp.recycle() } catch (_: Exception) {}
                    }
                }.start()
            }
        }, 90L)
    }

    private val stabilityGuard = FrameStabilityGuard()
    private var lastFen = ""
    private var lastResult: ChessEngine.AnalysisResult? = null
    private var legacyFromUci = ""
    private var legacyReplyUci = ""
    private var caption = ""
    private var planText = ""
    private var activeAltIdx = 0
    private var demoIdx = 0

    private var boardLeft = 0.0f
    private var boardTop = 0.320f
    private var boardSize = 1.0f

    private var voiceBtn: Button? = null
    private var pauseBtn: Button? = null
    private var flipBtn: Button? = null

    private fun buildForegroundNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(FGS_CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    FGS_CHANNEL_ID,
                    "IGRIS Chess Coach",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Visual fair-play chess arrows and hints (no auto-play)"
                    setSound(null, null)
                }
                nm.createNotificationChannel(ch)
            }
        }
        return NotificationCompat.Builder(this, FGS_CHANNEL_ID)
            .setContentTitle("IGRIS Chess Coach Active")
            .setContentText("Visual analysis only — tap X on bar to stop")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    private fun ensureForeground() {
        val notif = buildForegroundNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(FGS_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(FGS_NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            try { startForeground(FGS_NOTIF_ID, notif) } catch (_: Exception) {}
        }
    }

    private fun fmtMove(uci: String): String {
        if (uci.length < 4) return uci
        return "${uci.substring(0, 2)} to ${uci.substring(2, 4)}"
    }

    private fun speakCoach(forceSpeak: Boolean = false) {
        if (!ttsReady) return
        if (!voiceHintsEnabled && !forceSpeak) return
        val res = lastResult
        val msg = if (res != null && res.topMoves.isNotEmpty()) {
            val pick = res.topMoves[activeAltIdx.coerceIn(0, res.topMoves.lastIndex)]
            buildString {
                if (activeAltIdx == 0) append("Best chal: ${fmtMove(pick.uci)}. ")
                else append("Option ${activeAltIdx + 1}: ${fmtMove(pick.uci)}. ")
                if (pick.tag.isNotBlank()) append("${pick.tag}. ")
                if (pick.hinglishNote.isNotBlank()) append("${pick.hinglishNote} ")
                res.threats.firstOrNull()?.let { th ->
                    append("Savdhan: ${th.square} par ${th.piece} khatre me hai. ")
                }
            }
        } else if (legacyFromUci.length >= 4) {
            "Best chal: ${fmtMove(legacyFromUci)}. $planText"
        } else {
            if (forceSpeak) "Abhi koi board scan nahi hua hai — Scan ya Demo dabao." else return
        }
        try {
            tts?.speak(msg, TextToSpeech.QUEUE_FLUSH, null, "igris_chess_coach")
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            try {
                val res = tts?.setLanguage(Locale("en", "IN"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.language = Locale.US
                }
                tts?.setPitch(0.88f)
                tts?.setSpeechRate(0.98f)
            } catch (_: Exception) {}
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Android 12+/14+ requirement: always enter foreground before overlay logic
        ensureForeground()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        tts = TextToSpeech(this, this)
        try {
            val filter = android.content.IntentFilter(ACTION_REQUEST_SNAP)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(snapReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(snapReceiver, filter)
            }
            snapReceiverRegistered = true
        } catch (_: Exception) {}
        addArrowLayer()
        addControlBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureForeground()
        when (intent?.action) {
            ACTION_REQUEST_SNAP -> scanLiveBoard()
            ACTION_ANALYZE_FEN -> {
                val fen = intent.getStringExtra("fen") ?: ""
                val force = intent.getBooleanExtra("force", false)
                analyzeFenAsync(fen, force)
            }
            ACTION_SHOW_ARROW -> {
                val m = intent.getStringExtra("fromUci") ?: ""
                val r = intent.getStringExtra("replyUci") ?: ""
                val cap = intent.getStringExtra("caption") ?: ""
                val pl = intent.getStringExtra("plan") ?: ""
                legacyFromUci = m
                legacyReplyUci = r
                lastResult = null
                caption = cap.ifBlank { "Best: $m" }
                planText = pl
                activeAltIdx = 0
                arrowView?.invalidate()
                speakCoach(false)
            }
            ACTION_VOICE_HINT -> speakCoach(forceSpeak = true)
            ACTION_CLEAR -> clearBoard()
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun analyzeFenAsync(fen: String, force: Boolean) {
        val v = ChessEngine.validateFen(fen)
        if (!v.valid) {
            caption = "Invalid FEN: ${v.error}"
            arrowView?.invalidate()
            return
        }
        if (!stabilityGuard.accept(fen, force)) return
        lastFen = fen
        caption = "Analyzing..."
        arrowView?.invalidate()
        Thread {
            val res = ChessEngine.analyzeFen(fen, maxMillis = 300L, topN = 3)
            mainHandler.post {
                if (!res.valid) {
                    caption = "Scan err: ${res.error}"
                    arrowView?.invalidate()
                    return@post
                }
                lastResult = res
                legacyFromUci = ""
                legacyReplyUci = ""
                activeAltIdx = 0
                val best = res.topMoves.firstOrNull()
                val ev = ChessEngine.formatEval(res.evalCp, res.mateIn)
                caption = when {
                    res.fromBook && best != null -> "Book (${res.openingName}): ${best.uci} · $ev"
                    best != null -> "#1 ${best.uci} ($ev) · ${best.tag}"
                    else -> "Game Over ($ev)"
                }
                planText = when {
                    res.threats.isNotEmpty() -> res.threats.first().message
                    best != null -> "${best.hinglishNote} (d${res.depth} · ${res.elapsedMs}ms)"
                    else -> ""
                }
                arrowView?.invalidate()
                speakCoach(false)
            }
        }.start()
    }

    private fun clearBoard() {
        stabilityGuard.reset()
        lastResult = null
        legacyFromUci = ""
        legacyReplyUci = ""
        caption = ""
        planText = ""
        activeAltIdx = 0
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
            setPadding(10, 8, 10, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E607111F"))
                cornerRadius = 36f
                setStroke(2, Color.parseColor("#80FFD54F"))
            }
        }

        fun mkBtn(txt: String, bg: String, onClick: () -> Unit): Button =
            Button(this).apply {
                text = txt
                setTextColor(Color.WHITE)
                textSize = 10.5f
                isAllCaps = false
                minWidth = 0
                minimumWidth = 0
                setPadding(15, 5, 15, 5)
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bg))
                    cornerRadius = 22f
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(4, 0, 4, 0) }
                setOnClickListener { onClick() }
            }

        flipBtn = mkBtn("Flip:W", "#3949AB") {
            flipped = !flipped
            flipBtn?.text = if (flipped) "Flip:B" else "Flip:W"
            if (lastFen.isNotBlank()) {
                val parts = lastFen.trim().split(Regex("\\s+")).toMutableList()
                if (parts.size >= 2) {
                    parts[1] = if (flipped) "b" else "w"
                    val updated = parts.joinToString(" ")
                    if (ChessEngine.validateFen(updated).valid) {
                        analyzeFenAsync(updated, force = true)
                        return@mkBtn
                    }
                }
            }
            arrowView?.invalidate()
        }.also { row.addView(it) }

        row.addView(mkBtn("Scan", "#00838F") {
            sendBroadcast(Intent(ACTION_REQUEST_SNAP).setPackage(packageName))
        })

        row.addView(mkBtn("Alt", "#5E35B1") {
            val sz = lastResult?.topMoves?.size ?: 0
            if (sz > 1) {
                activeAltIdx = (activeAltIdx + 1) % sz
                val pick = lastResult!!.topMoves[activeAltIdx]
                caption = "#${activeAltIdx + 1} ${pick.uci} (${ChessEngine.formatEval(pick.scoreCp, pick.mateIn)}) · ${pick.tag}"
                planText = pick.hinglishNote
                arrowView?.invalidate()
                speakCoach(false)
            }
        })

        voiceBtn = mkBtn("Voice:ON", "#0277BD") {
            voiceHintsEnabled = !voiceHintsEnabled
            voiceBtn?.text = if (voiceHintsEnabled) "Voice:ON" else "Voice:OFF"
            if (voiceHintsEnabled) speakCoach(forceSpeak = true) else try { tts?.stop() } catch (_: Exception) {}
        }.also { row.addView(it) }

        pauseBtn = mkBtn("Hide", "#546E7A") {
            paused = !paused
            pauseBtn?.text = if (paused) "Show" else "Hide"
            arrowView?.invalidate()
        }.also { row.addView(it) }

        row.addView(mkBtn("Demo", "#EF6C00") {
            val demos = listOf(
                "r1bqkbnr/pppp1ppp/2n5/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R b KQkq - 3 3", // Italian Opening Book
                "r1bqkb1r/pppp1ppp/2n2n2/4p3/2B1P3/5N2/PPPP1PPP/RNBQK2R w KQkq - 4 4", // Engine tactics
                "6k1/5ppp/8/8/8/8/5PPP/4R1K1 w - - 0 1", // Back-rank mate in 1
                "r3k3/8/8/3N4/8/8/8/4K3 w - - 0 1" // Knight fork threat
            )
            val fen = demos[demoIdx % demos.size]
            demoIdx++
            analyzeFenAsync(fen, force = true)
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
        if (snapReceiverRegistered) {
            try { unregisterReceiver(snapReceiver) } catch (_: Exception) {}
            snapReceiverRegistered = false
        }
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { arrowView?.let { wm.removeView(it) } } catch (_: Exception) {}
        try { barView?.let { wm.removeView(it) } } catch (_: Exception) {}
        super.onDestroy()
    }

    inner class ArrowCanvasView(ctx: Context) : View(ctx) {
        private val bestLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#D900E676")
            style = Paint.Style.STROKE
            strokeWidth = 11f
            strokeCap = Paint.Cap.ROUND
        }
        private val bestFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4000E676")
            style = Paint.Style.FILL
        }
        private val alt2Line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B300E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
        }
        private val alt2Fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#2A00E5FF")
            style = Paint.Style.FILL
        }
        private val alt3Line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A6B388FF")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(14f, 14f), 0f)
        }
        private val alt3Fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22B388FF")
            style = Paint.Style.FILL
        }
        private val threatPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#EEFF5252")
            style = Paint.Style.STROKE
            strokeWidth = 7f
        }
        private val threatFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#35FF5252")
            style = Paint.Style.FILL
        }
        private val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FFD54F")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E607111F")
            style = Paint.Style.FILL
        }
        private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        private val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B3F5FF")
            textSize = 23f
            textAlign = Paint.Align.CENTER
        }
        private val headPath = Path()
        private val pillRect = RectF()

        private fun uciCenter(sq: String, bx: Float, by: Float, sqSz: Float): PointF? {
            if (sq.length < 2) return null
            val colRaw = "abcdefgh".indexOf(sq[0].lowercaseChar())
            val rankRaw = sq[1].digitToIntOrNull() ?: return null
            if (colRaw !in 0..7 || rankRaw !in 1..8) return null
            val col = if (flipped) 7 - colRaw else colRaw
            val row = if (flipped) rankRaw - 1 else 8 - rankRaw
            return PointF(bx + (col + 0.5f) * sqSz, by + (row + 0.5f) * sqSz)
        }

        private fun drawArrow(canvas: Canvas, uci: String, bx: Float, by: Float, sqSz: Float, lineP: Paint, fillP: Paint, solidHead: Boolean = true) {
            if (uci.length < 4) return
            val a = uciCenter(uci.substring(0, 2), bx, by, sqSz) ?: return
            val b = uciCenter(uci.substring(2, 4), bx, by, sqSz) ?: return
            canvas.drawCircle(a.x, a.y, sqSz * 0.30f, goldPaint)
            canvas.drawCircle(b.x, b.y, sqSz * 0.40f, fillP)
            canvas.drawCircle(b.x, b.y, sqSz * 0.40f, lineP)
            canvas.drawLine(a.x, a.y, b.x, b.y, lineP)

            val ang = atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())
            val headLen = sqSz * (if (solidHead) 0.30f else 0.22f)
            headPath.reset()
            headPath.moveTo(b.x, b.y)
            headPath.lineTo((b.x - headLen * cos(ang - 0.45)).toFloat(), (b.y - headLen * sin(ang - 0.45)).toFloat())
            headPath.lineTo((b.x - headLen * cos(ang + 0.45)).toFloat(), (b.y - headLen * sin(ang + 0.45)).toFloat())
            headPath.close()
            val prevStyle = lineP.style
            val prevFx = lineP.pathEffect
            lineP.pathEffect = null
            lineP.style = Paint.Style.FILL
            canvas.drawPath(headPath, lineP)
            lineP.style = prevStyle
            lineP.pathEffect = prevFx
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (paused) return
            val res = lastResult
            if (res == null && legacyFromUci.length < 4 && caption.isEmpty()) return
            val w = width.toFloat()
            val h = height.toFloat()
            val bSz = w * boardSize
            val bx = w * boardLeft
            val by = h * boardTop
            val sqSz = bSz / 8f

            // Red hanging-piece threat alerts
            res?.threats?.forEach { th ->
                uciCenter(th.square, bx, by, sqSz)?.let { pt ->
                    canvas.drawCircle(pt.x, pt.y, sqSz * 0.44f, threatFill)
                    canvas.drawCircle(pt.x, pt.y, sqSz * 0.44f, threatPaint)
                }
            }

            if (res != null && res.topMoves.isNotEmpty()) {
                // Draw secondary candidates dotted first so #1 stays crisp on top
                res.topMoves.forEachIndexed { idx, cand ->
                    if (idx == activeAltIdx) return@forEachIndexed
                    val lp = if (idx == 1) alt2Line else alt3Line
                    val fp = if (idx == 1) alt2Fill else alt3Fill
                    drawArrow(canvas, cand.uci, bx, by, sqSz, lp, fp, solidHead = false)
                }
                val mainCand = res.topMoves[activeAltIdx.coerceIn(0, res.topMoves.lastIndex)]
                drawArrow(canvas, mainCand.uci, bx, by, sqSz, bestLine, bestFill, solidHead = true)
            } else if (legacyFromUci.length >= 4) {
                if (legacyReplyUci.length >= 4) {
                    uciCenter(legacyReplyUci.substring(2, 4), bx, by, sqSz)?.let { rp ->
                        canvas.drawCircle(rp.x, rp.y, sqSz * 0.36f, alt2Line)
                    }
                }
                drawArrow(canvas, legacyFromUci, bx, by, sqSz, bestLine, bestFill, solidHead = true)
            }

            if (caption.isNotBlank()) {
                val py = (by - 210f).coerceAtLeast(185f)
                pillRect.set(24f, py - 46f, w - 24f, py + 44f)
                canvas.drawRoundRect(pillRect, 24f, 24f, pillBg)
                canvas.drawRoundRect(pillRect, 24f, 24f, if (res?.threats?.isNotEmpty() == true) threatPaint else goldPaint)
                canvas.drawText(caption.take(46), w / 2f, py - 6f, titlePaint)
                if (planText.isNotBlank()) {
                    canvas.drawText(planText.take(60), w / 2f, py + 26f, subPaint)
                }
            }
        }
    }
}
