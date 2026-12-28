package com.igris.assistant

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class GoldenOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class OrbState { IDLE, LISTENING, THINKING, SPEAKING }

    private var angle = 0f
    private var breathPhase = 0f
    private var targetAmp = 0.08f
    private var smoothAmp = 0.08f
    private var orbState = OrbState.LISTENING

    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val hexPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val reactiveRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val oval = RectF()
    private val hexPath = Path()

    private class Node(val x: Float, val y: Float, val z: Float)
    private val nodes = ArrayList<Node>()
    private val projX = FloatArray(48)
    private val projY = FloatArray(48)
    private val projZ = FloatArray(48)

    init {
        val count = 48
        val golden = PI * (3.0 - sqrt(5.0))
        for (i in 0 until count) {
            val y = 1.0 - (i.toDouble() / (count - 1)) * 2.0
            val r = sqrt((1.0 - y * y).coerceAtLeast(0.0))
            val theta = golden * i
            nodes.add(Node((cos(theta) * r).toFloat(), y.toFloat(), (sin(theta) * r).toFloat()))
        }
    }

    fun setAmplitude(amp: Float) {
        targetAmp = amp.coerceIn(0f, 1f)
    }

    fun setState(newState: OrbState) {
        orbState = newState
        if (newState == OrbState.IDLE) targetAmp = 0.08f
        if (newState == OrbState.THINKING) targetAmp = 0.28f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w / 2f
        val cy = h / 2f
        val baseR = min(w, h) * 0.28f

        breathPhase += when (orbState) {
            OrbState.SPEAKING -> 0.11f
            OrbState.THINKING -> 0.14f
            OrbState.LISTENING -> 0.055f
            OrbState.IDLE -> 0.035f
        }
        val stateAmp = when (orbState) {
            OrbState.SPEAKING -> 0.30f + (sin(breathPhase.toDouble()).toFloat() * 0.5f + 0.5f) * 0.42f
            OrbState.THINKING -> 0.24f + (sin((breathPhase * 1.4f).toDouble()).toFloat() * 0.5f + 0.5f) * 0.16f
            else -> targetAmp
        }
        smoothAmp += (stateAmp - smoothAmp) * 0.24f
        val spinBoost = when (orbState) {
            OrbState.THINKING -> 0.052f
            OrbState.SPEAKING -> 0.024f
            else -> 0.012f
        }
        angle += spinBoost + smoothAmp * 0.042f

        val pulse = 1f + smoothAmp * 0.26f
        val r = baseR * pulse

        // Outer amber plasma nebula core (shimmers brighter in THINKING/SPEAKING)
        val midR = if (orbState == OrbState.THINKING) 200 else 143
        val midG = if (orbState == OrbState.THINKING) 175 else 143
        val midB = if (orbState == OrbState.THINKING) 60 else 0
        corePaint.shader = RadialGradient(
            cx, cy, r * 1.48f,
            intArrayOf(
                Color.argb((170 + (smoothAmp * 70).toInt()).coerceAtMost(245), 255, 224, 130),
                Color.argb((95 + (smoothAmp * 55).toInt()).coerceAtMost(185), 255, if (orbState == OrbState.THINKING) 205 else midG, if (orbState == OrbState.THINKING) 75 else midB),
                Color.argb(34, midR / 2, 48, 0),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.28f, 0.62f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r * 1.48f, corePaint)

        // State-reactive outer halo ring
        if (orbState == OrbState.LISTENING || orbState == OrbState.SPEAKING) {
            val ringR = baseR * (1.42f + smoothAmp * 0.24f)
            reactiveRingPaint.strokeWidth = 3f + smoothAmp * 6.5f
            reactiveRingPaint.color = if (orbState == OrbState.SPEAKING) {
                Color.argb((95 + smoothAmp * 130).toInt().coerceIn(80, 235), 255, 235, 160)
            } else {
                Color.argb((80 + smoothAmp * 155).toInt().coerceIn(70, 240), 255, 198, 70)
            }
            canvas.drawCircle(cx, cy, ringR, reactiveRingPaint)
        } else if (orbState == OrbState.THINKING) {
            val spinR = baseR * 1.46f
            oval.set(cx - spinR, cy - spinR, cx + spinR, cy + spinR)
            reactiveRingPaint.strokeWidth = 4.5f
            val deg = (angle * 95f) % 360f
            reactiveRingPaint.color = Color.argb(215, 255, 240, 175)
            canvas.drawArc(oval, deg, 92f, false, reactiveRingPaint)
            reactiveRingPaint.color = Color.argb(125, 255, 179, 0)
            canvas.drawArc(oval, deg + 180f, 64f, false, reactiveRingPaint)
        }

        // Compass tick ring
        val tickInner = baseR * (1.28f + smoothAmp * 0.14f)
        val ticks = 72
        for (i in 0 until ticks) {
            val a = Math.toRadians((i * (360f / ticks)).toDouble()) + angle * 0.35
            val major = (i % 6 == 0)
            val len = if (major) baseR * 0.14f else baseR * (0.06f + smoothAmp * 0.11f)
            val x1 = cx + (cos(a) * tickInner).toFloat()
            val y1 = cy + (sin(a) * tickInner).toFloat()
            val x2 = cx + (cos(a) * (tickInner + len)).toFloat()
            val y2 = cy + (sin(a) * (tickInner + len)).toFloat()
            tickPaint.strokeWidth = if (major) 3.6f else 2f
            tickPaint.color = if (major) Color.argb(235, 255, 236, 179) else Color.argb(170, 255, 179, 0)
            canvas.drawLine(x1, y1, x2, y2, tickPaint)
        }

        // Orbiting glowing arcs
        for (k in 0 until 4) {
            val ar = r * (1.06f + k * 0.11f)
            val start = (angle * (45f + k * 14f) * (if (k % 2 == 0) 1f else -1f)) % 360f
            val sweep = 42f + k * 18f + smoothAmp * 26f
            oval.set(cx - ar, cy - ar, cx + ar, cy + ar)
            arcPaint.strokeWidth = if (k == 0) 3.5f else 2.2f
            arcPaint.color = if (k % 2 == 0) Color.argb(190, 255, 213, 79) else Color.argb(135, 255, 152, 0)
            canvas.drawArc(oval, start, sweep, false, arcPaint)
            canvas.drawArc(oval, start + 180f, sweep * 0.7f, false, arcPaint)
        }

        // 3D constellation sphere projection
        val cosY = cos(angle.toDouble()).toFloat()
        val sinY = sin(angle.toDouble()).toFloat()
        val tilt = 0.42f + sin(angle * 0.5f) * 0.18f
        val cosX = cos(tilt.toDouble()).toFloat()
        val sinX = sin(tilt.toDouble()).toFloat()

        for (i in nodes.indices) {
            val n = nodes[i]
            val rx = n.x * cosY + n.z * sinY
            val rz1 = -n.x * sinY + n.z * cosY
            val ry = n.y * cosX - rz1 * sinX
            val rz = n.y * sinX + rz1 * cosX
            val persp = 2.6f / (2.6f - rz * 0.85f)
            projX[i] = cx + rx * r * 0.88f * persp
            projY[i] = cy + ry * r * 0.88f * persp
            projZ[i] = rz
        }

        // Connecting constellation edges
        val maxD2 = (r * 0.62f) * (r * 0.62f)
        linePaint.strokeWidth = 1.6f
        for (i in nodes.indices) {
            for (j in i + 1 until nodes.size) {
                val dx = projX[i] - projX[j]
                val dy = projY[i] - projY[j]
                val d2 = dx * dx + dy * dy
                if (d2 < maxD2) {
                    val depth = ((projZ[i] + projZ[j]) * 0.25f + 0.5f).coerceIn(0f, 1f)
                    val alpha = ((1f - d2 / maxD2) * (65 + depth * 115 + smoothAmp * 60)).toInt().coerceIn(0, 220)
                    linePaint.color = Color.argb(alpha, 255, 220, 125)
                    canvas.drawLine(projX[i], projY[i], projX[j], projY[j], linePaint)
                }
            }
        }

        // Constellation nodes
        for (i in nodes.indices) {
            val depth = (projZ[i] * 0.5f + 0.5f).coerceIn(0f, 1f)
            val dr = (2.2f + depth * 3.8f) * (1f + smoothAmp * 0.35f)
            val alpha = (95 + depth * 160).toInt().coerceIn(60, 255)
            dotPaint.color = Color.argb(alpha, 255, 245, 200)
            canvas.drawCircle(projX[i], projY[i], dr, dotPaint)
        }

        // Nested rotating hexagons at core
        for (hIdx in 0 until 3) {
            val hr = baseR * (0.14f + hIdx * 0.085f) * (1f + smoothAmp * 0.38f)
            val hRot = angle * (if (hIdx % 2 == 0) 1.3f else -1.1f) + hIdx * 0.5f
            hexPath.reset()
            for (s in 0 until 6) {
                val a = hRot + (s * PI / 3.0).toFloat()
                val hx = cx + cos(a.toDouble()).toFloat() * hr
                val hy = cy + sin(a.toDouble()).toFloat() * hr
                if (s == 0) hexPath.moveTo(hx, hy) else hexPath.lineTo(hx, hy)
            }
            hexPath.close()
            hexPaint.strokeWidth = 3.2f - hIdx * 0.7f
            hexPaint.color = if (hIdx == 0) Color.argb(245, 255, 252, 230) else Color.argb(190 - hIdx * 35, 255, 193, 7)
            canvas.drawPath(hexPath, hexPaint)
        }

        postInvalidateOnAnimation()
    }
}
