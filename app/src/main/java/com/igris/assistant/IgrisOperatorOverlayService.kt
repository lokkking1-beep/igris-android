package com.igris.assistant

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class IgrisOperatorOverlayService : Service() {

    companion object {
        const val ACTION_STATUS = "com.igris.assistant.OP_STATUS"
        const val ACTION_HIDE = "com.igris.assistant.OP_HIDE"

        fun show(ctx: Context, msg: String) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(ctx)) return
            val i = Intent(ctx, IgrisOperatorOverlayService::class.java).apply {
                action = ACTION_STATUS
                putExtra("msg", msg)
            }
            try { ctx.startService(i) } catch (_: Exception) {}
        }

        fun hide(ctx: Context) {
            val i = Intent(ctx, IgrisOperatorOverlayService::class.java).apply { action = ACTION_HIDE }
            try { ctx.startService(i) } catch (_: Exception) {}
        }
    }

    private lateinit var wm: WindowManager
    private var card: View? = null
    private var statusTv: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        buildCard()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STATUS -> statusTv?.text = intent.getStringExtra("msg") ?: "Working..."
            ACTION_HIDE -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun buildCard() {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(22, 14, 16, 14)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EC07111E"))
                cornerRadius = 32f
                setStroke(2, Color.parseColor("#AA00E5FF"))
            }
        }

        val tv = TextView(this).apply {
            text = "IGRIS Operator ready..."
            setTextColor(Color.parseColor("#E0F7FA"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        statusTv = tv

        val stopBtn = Button(this).apply {
            text = "STOP"
            setTextColor(Color.WHITE)
            textSize = 11f
            isAllCaps = false
            minWidth = 0
            minimumWidth = 0
            setPadding(22, 8, 22, 8)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#D32F2F"))
                cornerRadius = 22f
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = 16 }
            setOnClickListener {
                IgrisUiOperator.stop()
                IgrisReflexRouter.vibrate(this@IgrisOperatorOverlayService, 60L)
                stopSelf()
            }
        }

        row.addView(tv)
        row.addView(stopBtn)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.90).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 110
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

        card = row
        try { wm.addView(card, lp) } catch (_: Exception) { stopSelf() }
    }

    override fun onDestroy() {
        try { card?.let { wm.removeView(it) } } catch (_: Exception) {}
        super.onDestroy()
    }
}
