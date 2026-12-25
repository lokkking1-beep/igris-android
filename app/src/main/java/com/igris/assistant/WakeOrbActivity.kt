package com.igris.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

class WakeOrbActivity : Activity() {

    private lateinit var orbView: GoldenOrbView
    private lateinit var labelView: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var audioThread: Thread? = null
    @Volatile private var running = false
    private var launchedMain = false
    private var wakeText = "igris"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        wakeText = intent?.getStringExtra("wake_text") ?: "igris"

        // Allow showing over lock screen & turning screen on
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(232, 3, 8, 16))
            setOnClickListener { openMainAndFinish() }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
        }

        orbView = GoldenOrbView(this)
        val orbParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        col.addView(orbView, orbParams)

        labelView = TextView(this).apply {
            text = "IGRIS · ARISE"
            setTextColor(Color.argb(235, 255, 213, 79))
            textSize = 15f
            typeface = Typeface.MONOSPACE
            letterSpacing = 0.25f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 120)
        }
        col.addView(labelView)
        root.addView(col)
        setContentView(root)

        playExistingWakeTone()
        startVoiceMeter()

        handler.postDelayed({ openMainAndFinish() }, 5500L)
    }

    private fun playExistingWakeTone() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 180)
            handler.postDelayed({ try { tg.release() } catch (_: Exception) {} }, 400L)
        } catch (_: Exception) {}
    }

    private fun startVoiceMeter() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        running = true
        audioThread = Thread {
            var recorder: AudioRecord? = null
            try {
                val sampleRate = 16000
                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                if (minBuf <= 0) return@Thread
                recorder = AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    minBuf
                )
                val buf = ShortArray(minBuf)
                recorder.startRecording()
                while (running) {
                    val read = recorder.read(buf, 0, buf.size)
                    if (read > 0) {
                        var sum = 0.0
                        for (i in 0 until read) sum += abs(buf[i].toDouble())
                        val avg = (sum / read) / 6500.0
                        val amp = avg.toFloat().coerceIn(0.05f, 1f)
                        runOnUiThread { orbView.setAmplitude(amp) }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
            }
        }
        audioThread?.start()
    }

    private fun openMainAndFinish() {
        if (launchedMain) return
        launchedMain = true
        stopMeter()
        handler.removeCallbacksAndMessages(null)
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_wake_word", true)
                putExtra("wake_text", wakeText)
            }
            startActivity(launch)
        } catch (_: Exception) {}
        finish()
    }

    private fun stopMeter() {
        running = false
        try { audioThread?.interrupt() } catch (_: Exception) {}
        audioThread = null
    }

    override fun onPause() {
        super.onPause()
        stopMeter()
    }

    override fun onDestroy() {
        stopMeter()
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
