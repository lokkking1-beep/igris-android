package com.igris.assistant

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast

class ChessOverlayService : Service() {

    private var wm: WindowManager? = null
    private var canvasView: ArrowCanvasView? = null
    private var barView: LinearLayout? = null

    private var fromUci: String = ""
    private var replyUci: String = ""
    private var caption: String = ""
    private var boardLeft: Float = 0.04f
    private var boardTop: Float = 0.24f
    private var boardSize: Float = 0.92f

    companion object {
        const val ACTION_SHOW_ARROW = "com.igris.assistant.CHESS_SHOW_ARROW"
        const val ACTION_CLEAR = "com.igris.assistant.CHESS_CLEAR"
        const val ACTION_STOP = "com.igris.assistant.CHESS_STOP"
        const val ACTION_REQUEST_SNAP = "com.igris.assistant.CHESS_REQUEST_SNAP"

        fun start(ctx: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) {
                Toast.makeText(ctx, "Turn ON 'Allow display over other apps' for IGRIS!", Toast.LENGTH_LONG).show()
                val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:" + ctx.packageName))
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(i)
                return
            }
            ctx.startService(Intent(ctx, ChessOverlayService::class.java))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        addArrowLayer()
        addControlBar()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW_ARROW -> {
                fromUci = intent.getStringExtra("fromUci") ?: ""
                replyUci = intent.getStringExtra("replyUci") ?: ""
                caption = intent.getStringExtra("caption") ?: ""
                boardLeft = intent.getFloatExtra("boardLeft", boardLeft)
                boardTop = intent.getFloatExtra("boardTop", boardTop)
                boardSize = intent.getFloatExtra("boardSize", boardSize)
                canvasView?.invalidate()
            }
            ACTION_CLEAR -> {
                fromUci = ""
                replyUci = ""
                caption = ""
                canvasView?.invalidate()
            }
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun addArrowLayer() {
        canvasView = ArrowCanvasView(this)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        wm?.addView(canvasView, lp)
    }

    private fun addControlBar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.parseColor("#CC0B1220"))
            setPadding(12, 8, 12, 8)
        }
        fun mkBtn(txt: String, bg: String, onClick: () -> Unit): Button =
            Button(this).apply {
                text = txt
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(bg))
                setPadding(18, 8, 18, 8)
                setOnClickListener { onClick() }
            }

        bar.addView(mkBtn("Demo", "#16A34A") {
            fromUci = "e2e4"
            replyUci = "e7e5"
            caption = "IGRIS Suggest: e2 → e4 (Center!) | Reply: e7e5"
            canvasView?.invalidate()
        })
        bar.addView(mkBtn("Snap", "#D4AF37") {
            Toast.makeText(this, "Overlay calibrated! v98 will plug Gemini Vision snap here.", Toast.LENGTH_SHORT).show()
            sendBroadcast(Intent(ACTION_REQUEST_SNAP).setPackage(packageName))
        })
        bar.addView(mkBtn("Clear", "#475569") {
            fromUci = ""
            replyUci = ""
            caption = ""
            canvasView?.invalidate()
        })
        bar.addView(mkBtn("X", "#DC2626") { stopSelf() })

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

        // Allow dragging the control bar cleanly
        var initY = 0
        var touchY = 0f
        bar.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> { initY = lp.y; touchY = ev.rawY; false }
                MotionEvent.ACTION_MOVE -> {
                    lp.y = initY + (ev.rawY - touchY).toInt()
                    try { wm?.updateViewLayout(bar, lp) } catch (_: Exception) {}
                    true
                }
                else -> false
            }
        }
        barView = bar
        wm?.addView(bar, lp)
    }

    override fun onDestroy() {
        try { canvasView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        try { barView?.let { wm?.removeView(it) } } catch (_: Exception) {}
        canvasView = null
        barView = null
        super.onDestroy()
    }

    inner class ArrowCanvasView(ctx: Context) : View(ctx) {
        private val goldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FACC15"); style = Paint.Style.STROKE; strokeWidth = 8f
        }
        private val greenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#22C55E"); style = Paint.Style.STROKE; strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
        }
        private val greenFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4422C55E"); style = Paint.Style.FILL
        }
        private val orangePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FB923C"); style = Paint.Style.STROKE; strokeWidth = 6f
            pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        }
        private val pillBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E60B1220"); style = Paint.Style.FILL
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textSize = 34f; textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        private fun uciCenter(sq: String, bx: Float, by: Float, sqSz: Float): PointF? {
            if (sq.length < 2) return null
            val col = "abcdefgh".indexOf(sq[0].lowercaseChar())
            val rank = sq[1].digitToIntOrNull() ?: return null
            if (col !in 0..7 || rank !in 1..8) return null
            val row = 8 - rank
            return PointF(bx + (col + 0.5f) * sqSz, by + (row + 0.5f) * sqSz)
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

            if (replyUci.length >= 4) {
                val rp = uciCenter(replyUci.substring(2, 4), bx, by, sqSz)
                if (rp != null) canvas.drawCircle(rp.x, rp.y, sqSz * 0.42f, orangePaint)
            }
            if (fromUci.length >= 4) {
                val a = uciCenter(fromUci.substring(0, 2), bx, by, sqSz)
                val b = uciCenter(fromUci.substring(2, 4), bx, by, sqSz)
                if (a != null && b != null) {
                    canvas.drawCircle(a.x, a.y, sqSz * 0.40f, goldPaint)
                    canvas.drawCircle(b.x, b.y, sqSz * 0.44f, greenFill)
                    canvas.drawCircle(b.x, b.y, sqSz * 0.44f, greenPaint)
                    canvas.drawLine(a.x, a.y, b.x, b.y, greenPaint)
                }
            }
            if (caption.isNotEmpty()) {
                val py = (by - 70f).coerceAtLeast(180f)
                val rect = RectF(28f, py - 44f, w - 28f, py + 24f)
                canvas.drawRoundRect(rect, 22f, 22f, pillBg)
                canvas.drawRoundRect(rect, 22f, 22f, goldPaint.apply { strokeWidth = 3f })
                goldPaint.strokeWidth = 8f
                canvas.drawText(caption.take(56), w / 2f, py, textPaint)
            }
        }
    }
}
