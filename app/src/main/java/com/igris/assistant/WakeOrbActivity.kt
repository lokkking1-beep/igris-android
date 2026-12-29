package com.igris.assistant

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.TypedValue
import android.view.Gravity
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class WakeOrbActivity : Activity() {
    private lateinit var orbView: GoldenOrbView
    private lateinit var stateTv: TextView
    private lateinit var statusTv: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var speechRec: SpeechRecognizer? = null
    private var handled = false
    private var retried = false
    private var isFollowUp = false
    private var wakeText: String = "arise"
    private var currentOrbState = GoldenOrbView.OrbState.LISTENING
    private var activeSpeechToken = 0L
    private var watchdogRunnable: Runnable? = null

    private fun isDeviceLocked(): Boolean {
        return try {
            val km = getSystemService(android.content.Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            km.isKeyguardLocked
        } catch (_: Exception) {
            false
        }
    }

    private fun setOrbState(state: GoldenOrbView.OrbState, label: String? = null) {
        currentOrbState = state
        runOnUiThread {
            if (::orbView.isInitialized) orbView.setState(state)
            if (::stateTv.isInitialized) {
                stateTv.text = label ?: when (state) {
                    GoldenOrbView.OrbState.LISTENING -> if (isFollowUp) "FOLLOW-UP · 4s" else "LISTENING"
                    GoldenOrbView.OrbState.THINKING -> "THINKING"
                    GoldenOrbView.OrbState.SPEAKING -> "SPEAKING"
                    GoldenOrbView.OrbState.IDLE -> if (isDeviceLocked()) "LOCK SCREEN" else "READY"
                }
            }
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initOrbTts()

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
        wakeText = intent?.getStringExtra("wake_text") ?: "arise"

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#B804070F"))
            setOnClickListener {
                if (isDeviceLocked()) {
                    closeOrbSmoothly()
                } else if (currentOrbState == GoldenOrbView.OrbState.SPEAKING) {
                    stopAllOrbAudio()
                    startFollowUpListening()
                } else {
                    openMainAndFinish(null)
                }
            }
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }

        orbView = GoldenOrbView(this).apply {
            isClickable = true
            setOnClickListener {
                when (currentOrbState) {
                    GoldenOrbView.OrbState.SPEAKING -> {
                        stopAllOrbAudio()
                        startFollowUpListening()
                    }
                    GoldenOrbView.OrbState.LISTENING -> closeOrbSmoothly()
                    else -> {
                        stopAllOrbAudio()
                        startFollowUpListening()
                    }
                }
            }
        }
        val orbSize = (resources.displayMetrics.widthPixels * 0.72f).toInt()
        col.addView(orbView, LinearLayout.LayoutParams(orbSize, orbSize))

        val titleTv = TextView(this).apply {
            text = "IGRIS · ARISE"
            setTextColor(Color.parseColor("#FDE68A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.2f
            gravity = Gravity.CENTER
        }
        col.addView(titleTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        stateTv = TextView(this).apply {
            text = if (isDeviceLocked()) "LISTENING · LOCKED" else "LISTENING"
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.16f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#661E293B"))
                cornerRadius = dp(999).toFloat()
                setStroke(dp(1), Color.parseColor("#55FBBF24"))
            }
        }
        col.addView(stateTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        statusTv = TextView(this).apply {
            text = "Sun raha hoon boss..."
            setTextColor(Color.parseColor("#F1F5F9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            gravity = Gravity.CENTER
            maxLines = 4
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(18), dp(11), dp(18), dp(11))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.parseColor("#CC0B1220"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#55FDE68A"))
            }
        }
        col.addView(statusTv, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = dp(12)
            leftMargin = dp(18)
            rightMargin = dp(18)
        })

        root.addView(col, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)

        try { IgrisWakeService.pauseForOrb() } catch (_: Exception) {}
        setOrbState(GoldenOrbView.OrbState.LISTENING, if (isDeviceLocked()) "LISTENING · LOCKED" else "LISTENING")
        playWakeBeep()
        // Short delay so wake chime never bleeds into mic input
        handler.postDelayed({ startOrbListening() }, 550L)
        // Safety timeout: never launch MainActivity when locked
        handler.postDelayed({
            if (!handled) {
                if (isDeviceLocked()) closeOrbSmoothly() else openMainAndFinish(null)
            }
        }, 12000L)
    }

    private fun closeOrbSmoothly() {
        handled = true
        stopRecognizer()
        stopAllOrbAudio()
        handler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            finishAndRemoveTask()
        } else {
            finish()
        }
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        closeOrbSmoothly()
    }

    private fun playWakeBeep() {
        try {
            val am = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            if (am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 65)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 130)
            handler.postDelayed({ try { tg.release() } catch (_: Exception) {} }, 220L)
        } catch (_: Exception) {}
    }

    @Volatile private var skipWhisperOnce = false
    @Volatile private var whisperCancelled = false

    private fun startWhisperListening(groqKey: String) {
        if (handled) return
        stopAllOrbAudio()
        whisperCancelled = false
        setOrbState(GoldenOrbView.OrbState.LISTENING)
        statusTv.text = if (isFollowUp) "Kuch aur boss?" else "Sun raha hoon boss..."
        val appCtx = applicationContext
        Thread {
            var recorder: android.media.AudioRecord? = null
            var fallbackReason = ""
            try {
                val sampleRate = 16000
                val channel = android.media.AudioFormat.CHANNEL_IN_MONO
                val encoding = android.media.AudioFormat.ENCODING_PCM_16BIT
                val minBuf = android.media.AudioRecord.getMinBufferSize(sampleRate, channel, encoding)
                val bufSize = maxOf(minBuf * 2, sampleRate)
                recorder = android.media.AudioRecord(
                    android.media.MediaRecorder.AudioSource.MIC,
                    sampleRate, channel, encoding, bufSize
                )
                if (recorder.state != android.media.AudioRecord.STATE_INITIALIZED) {
                    throw RuntimeException("AudioRecord init failed")
                }
                val pcmOut = java.io.ByteArrayOutputStream()
                val readBuf = ShortArray(1600) // 100ms chunks at 16kHz
                recorder.startRecording()

                val startMs = System.currentTimeMillis()
                var speechStarted = false
                var lastVoiceMs = startMs
                val threshold = 650.0
                val maxWaitNoSpeech = if (isFollowUp) 4000L else 3200L

                while (!whisperCancelled && !handled) {
                    val n = recorder.read(readBuf, 0, readBuf.size)
                    if (n <= 0) continue
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = readBuf[i].toDouble()
                        sumSq += v * v
                    }
                    val rms = kotlin.math.sqrt(sumSq / n)
                    val liveAmp = (rms / 3200.0).toFloat().coerceIn(0.10f, 1.0f)
                    runOnUiThread { if (!handled) orbView.setAmplitude(liveAmp) }
                    val bb = java.nio.ByteBuffer.allocate(n * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) bb.putShort(readBuf[i])
                    pcmOut.write(bb.array())

                    val now = System.currentTimeMillis()
                    if (rms >= threshold) {
                        speechStarted = true
                        lastVoiceMs = now
                    }
                    if (!speechStarted && now - startMs > maxWaitNoSpeech) {
                        break
                    }
                    if (speechStarted && now - lastVoiceMs > 1100L) {
                        break
                    }
                    if (now - startMs > 6500L) {
                        break
                    }
                }
                try { recorder.stop() } catch (_: Exception) {}
                try { recorder.release() } catch (_: Exception) {}
                recorder = null

                if (whisperCancelled || handled) return@Thread
                val pcm = pcmOut.toByteArray()
                if (!speechStarted || pcm.size < 6400) {
                    if (isFollowUp) {
                        runOnUiThread { closeOrbSmoothly() }
                        return@Thread
                    }
                    fallbackReason = "no_speech"
                } else {
                    runOnUiThread {
                        if (!handled) {
                            setOrbState(GoldenOrbView.OrbState.THINKING)
                            statusTv.text = "Samajh raha hoon..."
                        }
                    }
                    val wav = java.io.ByteArrayOutputStream(44 + pcm.size)
                    val totalDataLen = pcm.size + 36
                    val byteRate = sampleRate * 2
                    val hdr = java.nio.ByteBuffer.allocate(44).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
                    hdr.putInt(totalDataLen)
                    hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
                    hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
                    hdr.putInt(16)
                    hdr.putShort(1.toShort())
                    hdr.putShort(1.toShort())
                    hdr.putInt(sampleRate)
                    hdr.putInt(byteRate)
                    hdr.putShort(2.toShort())
                    hdr.putShort(16.toShort())
                    hdr.put("data".toByteArray(Charsets.US_ASCII))
                    hdr.putInt(pcm.size)
                    wav.write(hdr.array())
                    wav.write(pcm)
                    val wavBytes = wav.toByteArray()

                    val boundary = "----IgrisWhisper${System.currentTimeMillis()}"
                    val conn = (java.net.URL("https://api.groq.com/openai/v1/audio/transcriptions").openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 8000
                        readTimeout = 12000
                        setRequestProperty("Authorization", "Bearer $groqKey")
                        setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    }
                    java.io.DataOutputStream(conn.outputStream).use { dos ->
                        fun writeField(name: String, value: String) {
                            dos.writeBytes("--$boundary\r\n")
                            dos.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                            dos.write(value.toByteArray(Charsets.UTF_8))
                            dos.writeBytes("\r\n")
                        }
                        writeField("model", "whisper-large-v3")
                        writeField("prompt", "Igris, Pappa, Mummy, Aai, Baba, GamerFleet, YouTube, WhatsApp, Instagram, camera, torch, battery, latest video, call karo, phone lav, ughda, batti jalao.")
                        dos.writeBytes("--$boundary\r\n")
                        dos.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"cmd.wav\"\r\n")
                        dos.writeBytes("Content-Type: audio/wav\r\n\r\n")
                        dos.write(wavBytes)
                        dos.writeBytes("\r\n--$boundary--\r\n")
                        dos.flush()
                    }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    conn.disconnect()
                    if (code in 200..299) {
                        val txt = org.json.JSONObject(body).optString("text", "").trim()
                        if (txt.isNotBlank()) {
                            try {
                                val sp = appCtx.getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                                val prev = sp.getString("log", "") ?: ""
                                val lines = (prev.split("\n").filter { it.isNotBlank() } + "ORB_WHISPER | $txt").takeLast(40)
                                sp.edit().putString("log", lines.joinToString("\n")).apply()
                            } catch (_: Exception) {}
                            runOnUiThread { if (!handled) handleSpokenCommand(txt) }
                            return@Thread
                        } else {
                            fallbackReason = "empty_text"
                        }
                    } else {
                        fallbackReason = "http_$code"
                    }
                }
            } catch (e: Exception) {
                fallbackReason = e.javaClass.simpleName
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
            }
            if (!whisperCancelled && !handled) {
                try {
                    val sp = appCtx.getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    val prev = sp.getString("log", "") ?: ""
                    val lines = (prev.split("\n").filter { it.isNotBlank() } + "ORB_WHISPER_FB | $fallbackReason").takeLast(40)
                    sp.edit().putString("log", lines.joinToString("\n")).apply()
                } catch (_: Exception) {}
                runOnUiThread {
                    if (!handled) {
                        skipWhisperOnce = true
                        startOrbListening()
                    }
                }
            }
        }.start()
    }

    private fun startFollowUpListening() {
        handler.removeCallbacksAndMessages(null)
        stopAllOrbAudio()
        stopRecognizer()
        handled = false
        retried = false
        isFollowUp = true
        aiRoutedOnce = false
        setOrbState(GoldenOrbView.OrbState.LISTENING, "FOLLOW-UP · 4s")
        statusTv.text = "Kuch aur boss?"
        handler.postDelayed({
            if (!handled && isFollowUp) closeOrbSmoothly()
        }, 4200L)
        startOrbListening()
    }

    private fun startOrbListening() {
        if (handled) return
        stopAllOrbAudio()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            statusTv.text = "Mic permission missing"
            if (isDeviceLocked()) handler.postDelayed({ closeOrbSmoothly() }, 1200L) else openMainAndFinish(null)
            return
        }
        if (!skipWhisperOnce) {
            val gk = try {
                getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, android.content.Context.MODE_PRIVATE)
                    .getString(IgrisReplyOverlayService.KEY_GROQ, "")?.trim().orEmpty()
            } catch (_: Exception) { "" }
            if (gk.startsWith("gsk_") && gk.length >= 25) {
                startWhisperListening(gk)
                return
            }
        }
        skipWhisperOnce = false
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (isDeviceLocked()) closeOrbSmoothly() else openMainAndFinish(null)
            return
        }
        try {
            stopRecognizer()
            setOrbState(GoldenOrbView.OrbState.LISTENING)
            speechRec = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        runOnUiThread {
                            setOrbState(GoldenOrbView.OrbState.LISTENING)
                            statusTv.text = if (isFollowUp) "Kuch aur boss?" else "Sun raha hoon boss..."
                            orbView.setAmplitude(0.25f)
                        }
                    }

                    override fun onBeginningOfSpeech() {
                        handler.removeCallbacksAndMessages(null)
                        runOnUiThread { orbView.setAmplitude(0.55f) }
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val amp = ((rmsdB + 2f) / 10f).coerceIn(0.08f, 1.0f)
                        runOnUiThread { orbView.setAmplitude(amp) }
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        runOnUiThread {
                            setOrbState(GoldenOrbView.OrbState.THINKING)
                            statusTv.text = "Samajh raha hoon..."
                        }
                    }

                    override fun onError(error: Int) {
                        if (handled) return
                        runOnUiThread {
                            if (isFollowUp) {
                                closeOrbSmoothly()
                                return@runOnUiThread
                            }
                            if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) && !retried) {
                                retried = true
                                statusTv.text = "Dobara sun raha hoon..."
                                stopRecognizer()
                                handler.postDelayed({ startOrbListening() }, 400L)
                                return@runOnUiThread
                            }
                            logVoiceToBug("ORB_ERR", "Mic err=$error")
                            if (isDeviceLocked()) {
                                statusTv.text = "Aawaz samajh nahi aayi — phir bolo"
                                handler.postDelayed({ closeOrbSmoothly() }, 900L)
                            } else {
                                statusTv.text = "Mic err=$error — opening IGRIS"
                                handler.postDelayed({ openMainAndFinish(null) }, 350L)
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        if (handled) return
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val cmd = matches?.firstOrNull()?.trim().orEmpty()
                        if (cmd.isBlank()) {
                            if (isDeviceLocked() || isFollowUp) closeOrbSmoothly() else openMainAndFinish(null)
                            return
                        }
                        handleSpokenCommand(cmd)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val pTxt = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                        if (!pTxt.isNullOrBlank()) {
                            runOnUiThread { statusTv.text = pTxt }
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val ri = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }
            speechRec?.startListening(ri)
        } catch (_: Exception) {
            if (isDeviceLocked()) closeOrbSmoothly() else openMainAndFinish(null)
        }
    }

    private fun normalizeVoiceCmd(raw: String): String {
        var t = raw.trim().lowercase(Locale.ROOT)
        // Common STT app-name fixes
        val fixes = listOf(
            "what's app" to "whatsapp",
            "whats app" to "whatsapp",
            "watsapp" to "whatsapp",
            "what app" to "whatsapp",
            "whatsapp" to "whatsapp",
            "you tube" to "youtube",
            "u tube" to "youtube",
            "yutub" to "youtube",
            "utube" to "youtube",
            "insta gram" to "instagram",
            "instagrm" to "instagram",
            "tele gram" to "telegram",
            "face book" to "facebook",
            "snap chat" to "snapchat",
            "g pay" to "gpay",
            "google pay" to "gpay",
            "phone pay" to "phonepe",
            "pay tm" to "paytm",
            "gamer flat" to "gamerfleet",
            "gamer flip" to "gamerfleet",
            "gamer flit" to "gamerfleet",
            "gamer flight" to "gamerfleet",
            "garfleet" to "gamerfleet",
            "batti jalao" to "torch on",
            "batti chalu" to "torch on",
            "batti band" to "torch off",
            "flash on" to "torch on",
            "flash off" to "torch off",
            "flashlight on" to "torch on",
            "flashlight off" to "torch off",
            "टॉर्च चालू" to "torch on",
            "टॉर्च बंद" to "torch off",
            "बत्ती चालू" to "torch on",
            "बत्ती बंद" to "torch off",
            "उजेड चालू" to "torch on",
            "उजेड बंद" to "torch off",
            "फ्लॅशलाइट चालू" to "torch on",
            "फ्लॅशलाइट बंद" to "torch off",
            "कॅमेरा उघडा" to "camera open",
            "कैमरा खोलो" to "camera open",
            "camera kholo" to "camera open",
            "camera ughda" to "camera open",
            "photo khicho" to "camera open",
            "selfie lo" to "camera open",
            "ughada" to "open",
            "ughda" to "open",
            "ughad" to "open",
            "उघडा" to "open",
            "उघड" to "open"
        )
        for ((bad, good) in fixes) {
            if (t.contains(bad)) t = t.replace(bad, good)
        }
        // Single-word STT verb/alias fixes
        t = t.replace(Regex("\\b(col|kol|kaal)\\b"), "call")
            .replace(Regex("\\b(lest|letest)\\b"), "latest")
            .replace(Regex("\\s+"), " ")
            .trim()
        return t
    }

    private fun phoneticNorm(raw: String): String {
        var t = raw.lowercase(Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val parts = t.split(" ").map { w ->
            when {
                w.length > 5 && w.endsWith("nna") -> w.dropLast(3)
                w.length > 5 && w.endsWith("anna") -> w.dropLast(2)
                w.length > 4 && (w.endsWith("laa") || w.endsWith("cha")) -> w.dropLast(3)
                w.length > 4 && (w.endsWith("la") || w.endsWith("na") || w.endsWith("ji")) -> w.dropLast(2)
                else -> w
            }
        }
        t = parts.joinToString(" ")
        t = t.replace("aa", "a")
            .replace("ee", "i")
            .replace("oo", "u")
            .replace("ph", "f")
            .replace("bh", "b")
            .replace("dh", "d")
            .replace("th", "t")
            .replace("gh", "g")
            .replace("kh", "k")
            .replace("sh", "s")
            .replace("w", "v")
            .replace("z", "j")
            .replace(Regex("([a-z])\\1+"), "$1")
        return t.trim()
    }

    private fun editDist(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in a.indices) {
            curr[0] = i + 1
            for (j in b.indices) {
                val cost = if (a[i] == b[j]) 0 else 1
                curr[j + 1] = minOf(curr[j] + 1, prev[j + 1] + 1, prev[j] + cost)
            }
            val tmp = prev; prev = curr; curr = tmp
        }
        return prev[b.length]
    }

    private fun contactAliases(raw: String): Set<String> {
        val q = raw.lowercase(Locale.ROOT).trim()
        val qp = phoneticNorm(q)
        val groups = listOf(
            listOf("papa", "pappa", "baba", "dad", "daddy", "father", "pitaji", "pita", "appa", "abba", "abbu", "पापा", "पप्पा", "बाबा", "डॅड", "पिताजी", "आप्पा", "अब्बा"),
            listOf("mummy", "mummi", "mom", "mum", "maa", "ma", "mataji", "mata", "aai", "ai", "amma", "ammi", "मम्मी", "ममी", "आई", "माँ", "मां", "अम्मा", "अम्मी"),
            listOf("bhai", "bhau", "bhaiya", "bhayya", "dada", "bro", "brother", "anna", "भाई", "भाऊ", "भैया", "दादा"),
            listOf("didi", "tai", "behen", "bahan", "bahin", "sis", "sister", "di", "दीदी", "ताई", "बहन", "बहीण"),
            listOf("kaka", "chacha", "uncle", "काका", "चाचा"),
            listOf("kaki", "chachi", "aunty", "aunt", "काकी", "चाची"),
            listOf("mama", "मामा"),
            listOf("mami", "मामी"),
            listOf("mavshi", "mausi", "masi", "मावशी", "मौसी", "मासी"),
            listOf("atya", "bua", "foi", "आत्या", "बुआ"),
            listOf("ajoba", "dadaji", "grandpa", "आजोबा", "दादाजी"),
            listOf("aji", "aaji", "dadi", "dadiji", "grandma", "आजी", "दादी", "दादीजी"),
            listOf("nana", "nanaji", "नाना", "नानाजी"),
            listOf("nani", "naniji", "नानी", "नानीजी"),
            listOf("wife", "biwi", "bayko", "बायको", "बीवी"),
            listOf("ghar", "home", "house", "घर"),
            listOf("dost", "friend", "mitra", "दोस्त", "मित्र"),
            listOf("boss", "sir", "saheb", "sahab", "सर", "साहेब"),
            listOf("bhabhi", "vahini", "वहनी", "भाभी"),
            listOf("jiju", "bhauji", "mevna", "जीजू", "भाऊजी"),
            listOf("office", "kaam", "work", "ऑफिस", "काम"),
            listOf("dukaan", "dokan", "shop", "store", "दुकान"),
            listOf("doctor", "dr", "dawakhana", "hospital", "डॉक्टर", "दवाखाना"),
            listOf("fufa", "fufi", "mausa", "kaku", "काकू", "फूफा", "फूफी")
        )
        val out = linkedSetOf(q)
        if (qp.isNotBlank()) out.add(qp)
        for (g in groups) {
            if (g.any { it == q || phoneticNorm(it) == qp }) out.addAll(g)
        }
        return out
    }

    @Volatile private var aiRoutedOnce = false

    private fun forwardToMain(cmd: String) {
        if (isDeviceLocked()) {
            answerGeneralQueryLocked(cmd)
            return
        }
        try { logVoiceToBug("ORB_FWD", "Heard=\"$cmd\" -> MainActivity") } catch (_: Exception) {}
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_wake_word", true)
                putExtra("wake_text", cmd)
            }
            startActivity(launch)
        } catch (_: Exception) {}
        finish()
    }

    private fun replyAndFollowUp(msg: String, allowFollowUp: Boolean = true) {
        runOnUiThread {
            statusTv.text = msg
            if (allowFollowUp) {
                speakOrb(msg, allowFollowUp = true)
            } else {
                speakOrb(msg, allowFollowUp = false) { closeOrbSmoothly() }
            }
        }
    }

    private fun isStopWord(normCmd: String): Boolean {
        val lc = normCmd.lowercase(Locale.ROOT).trim()
        return lc in setOf(
            "stop", "chup", "band karo", "orb band karo", "bye", "alvida",
            "bas", "ruk", "ruko", "cancel", "nothing", "kuch nahi", "nahi kuch",
            "thank you", "thanks", "shukriya", "ok bye", "good night bye"
        )
    }

    private fun getPrivacyBlockReason(normCmd: String): String? {
        val lc = normCmd.lowercase(Locale.ROOT)
        // Sensitive personal data (WhatsApp messages, notifications, memory, passwords, API keys, contact numbers)
        if (Regex("(last\\s+message|aakhri\\s+message|whatsapp|unread|notification|naya\\s+message|message\\s+aaya|message\\s+check|pc\\s+clipboard)").containsMatchIn(lc)) {
            return "Sir, privacy ke liye pehle phone unlock karo."
        }
        if (Regex("(memory\\s+dikhao|show\\s+memory|yaad\\s+rakh|yaad\\s+rakho|password|passcode|otp|api\\s*key|secret|pin\\s+batao|bank|upi|private)").containsMatchIn(lc)) {
            return "Sir, privacy ke liye pehle phone unlock karo."
        }
        if (Regex("(ka\\s+number|phone\\s+number|mobile\\s+number|number\\s+batao|number\\s+kya|number\\s+of\\s+|nickname|missed\\s+call.*clear|wapas\\s+call|call\\s+back|callback|dubara\\s+call)").containsMatchIn(lc)) {
            return "Sir, privacy ke liye pehle phone unlock karo."
        }
        // App launches, calls, browser, camera, maps
        if (Regex("\\b(open|kholo|khol|launch|call|dial|send|bhejo|instagram|telegram|chrome|youtube|maps|camera|settings|whatsapp|gpay|phonepe|paytm|spotify|snapchat|facebook)\\b").containsMatchIn(lc)
            && !lc.contains("pc ") && !lc.contains("laptop ") && !lc.contains("torch") && !lc.contains("volume") && !lc.contains("task")) {
            return "Sir, privacy ke liye pehle phone unlock karo."
        }
        return null
    }

    private fun dispatchMediaKey(keyCode: Int): Boolean {
        return try {
            val am = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            val now = android.os.SystemClock.uptimeMillis()
            am.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_DOWN, keyCode, 0))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(now, now, android.view.KeyEvent.ACTION_UP, keyCode, 0))
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun getDndSilentStatus(): String {
        val am = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
        val ringer = when (am.ringerMode) {
            AudioManager.RINGER_MODE_SILENT -> "Silent"
            AudioManager.RINGER_MODE_VIBRATE -> "Vibrate"
            else -> "Normal"
        }
        val dnd = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val nm = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                when (nm.currentInterruptionFilter) {
                    android.app.NotificationManager.INTERRUPTION_FILTER_NONE -> "DND ON (Total silence)"
                    android.app.NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "DND ON (Priority only)"
                    android.app.NotificationManager.INTERRUPTION_FILTER_ALARMS -> "DND ON (Alarms only)"
                    else -> "DND OFF"
                }
            } else "DND status unavailable"
        } catch (_: Exception) { "DND status unavailable" }
        val vol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val pct = (vol * 100) / maxVol
        return "Phone $ringer mode par hai, $dnd, aur media volume $pct percent hai."
    }

    private fun readLocalTasks(): org.json.JSONArray {
        return try {
            val raw = getSharedPreferences("igris_state", android.content.Context.MODE_PRIVATE)
                .getString("tasks_json", "[]") ?: "[]"
            org.json.JSONArray(raw)
        } catch (_: Exception) {
            org.json.JSONArray()
        }
    }

    private fun handleTasksLocked(cmd: String, normCmd: String): Boolean {
        val lc = normCmd.lowercase(Locale.ROOT).trim()
        if (lc.startsWith("add task ") || lc.startsWith("task add ")) {
            val txt = cmd.replace(Regex("^(?:add\\s+task|task\\s+add)\\s+", RegexOption.IGNORE_CASE), "").trim()
            if (txt.isBlank()) {
                replyAndFollowUp("Boss, task ka naam bhi bolo.")
                return true
            }
            val arr = readLocalTasks()
            val item = org.json.JSONObject()
                .put("id", "tk_${System.currentTimeMillis()}")
                .put("text", txt.take(120))
                .put("done", false)
            arr.put(item)
            var pending = 0
            for (i in 0 until arr.length()) {
                if (arr.optJSONObject(i)?.optBoolean("done", false) == false) pending++
            }
            getSharedPreferences("igris_state", android.content.Context.MODE_PRIVATE).edit()
                .putString("tasks_json", arr.toString())
                .putInt("pending_tasks", pending)
                .apply()
            replyAndFollowUp("Task add kar diya: $txt. Ab $pending pending tasks hain.")
            return true
        }
        if (lc.contains("tasks dikhao") || lc.contains("show tasks") || lc.contains("pending tasks") || lc == "tasks" || lc.contains("mere tasks")) {
            val arr = readLocalTasks()
            val pendingList = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (!o.optBoolean("done", false)) {
                    val t = o.optString("text", "").trim()
                    if (t.isNotEmpty()) pendingList.add(t)
                }
            }
            val msg = if (pendingList.isEmpty()) {
                val count = getSharedPreferences("igris_state", android.content.Context.MODE_PRIVATE).getInt("pending_tasks", 0)
                if (count > 0) "Aapke $count pending tasks hain. Details ke liye app ek baar open karo."
                else "Abhi koi pending task nahi hai boss."
            } else {
                "Pending tasks: " + pendingList.take(4).mapIndexed { idx, s -> "${idx + 1}. $s" }.joinToString(", ")
            }
            replyAndFollowUp(msg)
            return true
        }
        return false
    }

    private fun extractCleanTopic(raw: String): String {
        return raw.replace(Regex("(?i)\\b(mujhe|please|plz|zara|batao|btao|tell me|what is|who is|where is|when is|ke bare mein|ke baare mein|ke bare me|ke baare me|kya hai|kaun hai|kahan hai|kaha hai|define|meaning of|about|search|explain|igris|arise)\\b"), " ")
            .replace(Regex("[?!.,;:]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private val ORB_USER_AGENT = "IGRIS-Android/1.0 (https://github.com/lokkking1-beep/igris-android)"

    private fun shortHost(urlStr: String): String =
        try { java.net.URL(urlStr).host ?: urlStr.take(40) } catch (_: Exception) { urlStr.take(40) }

    private fun httpGetDetailed(urlStr: String, timeoutMs: Int = 8000): Pair<String, String> {
        var conn: java.net.HttpURLConnection? = null
        return try {
            conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", ORB_USER_AGENT)
                setRequestProperty("Accept", "application/json, text/xml, text/plain, */*")
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code in 200..299) {
                body to ""
            } else {
                "" to "${shortHost(urlStr)} HTTP $code"
            }
        } catch (e: Exception) {
            "" to "${shortHost(urlStr)} ${e.javaClass.simpleName}: ${e.message ?: "err"}"
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    private fun httpGetText(urlStr: String, timeoutMs: Int = 8000): String {
        val (body, err) = httpGetDetailed(urlStr, timeoutMs)
        if (err.isNotBlank()) {
            try { logVoiceToBug("ORB_HTTP_ERR", err.take(120)) } catch (_: Exception) {}
        }
        return body
    }

    private fun fetchLiveWebSummary(topicRaw: String, errCollector: MutableList<String>? = null): String {
        val topic = extractCleanTopic(topicRaw).ifBlank { topicRaw.trim() }.take(80)
        if (topic.isBlank()) return ""
        val enc = java.net.URLEncoder.encode(topic, "UTF-8")
        // 1) DuckDuckGo Instant Answer
        try {
            val (body, err) = httpGetDetailed("https://api.duckduckgo.com/?q=$enc&format=json&no_html=1&skip_disambig=1", 7000)
            if (err.isNotBlank()) errCollector?.add(err)
            if (body.isNotBlank()) {
                val o = org.json.JSONObject(body)
                val abs = o.optString("AbstractText", "").trim()
                if (abs.length > 20) return abs.take(360)
                val ans = o.optString("Answer", "").trim()
                if (ans.length > 10) return ans.take(300)
            }
        } catch (e: Exception) { errCollector?.add("duckduckgo ${e.message ?: "err"}") }
        // 2) Wikipedia REST Summary (English)
        try {
            val slug = java.net.URLEncoder.encode(topic.replace(" ", "_"), "UTF-8")
            val (body, err) = httpGetDetailed("https://en.wikipedia.org/api/rest_v1/page/summary/$slug", 7000)
            if (err.isNotBlank() && !err.contains("HTTP 404")) errCollector?.add(err)
            if (body.isNotBlank()) {
                val ext = org.json.JSONObject(body).optString("extract", "").trim()
                if (ext.length > 25) return ext.take(360)
            }
        } catch (e: Exception) { errCollector?.add("wiki-rest ${e.message ?: "err"}") }
        // 3) Wikipedia Search fallback
        try {
            val (sBody, sErr) = httpGetDetailed("https://en.wikipedia.org/w/api.php?action=opensearch&search=$enc&limit=1&format=json", 7000)
            if (sErr.isNotBlank()) errCollector?.add(sErr)
            if (sBody.isNotBlank()) {
                val arr = org.json.JSONArray(sBody)
                val titles = arr.optJSONArray(1)
                val best = titles?.optString(0, "")?.trim().orEmpty()
                if (best.isNotBlank()) {
                    val slug = java.net.URLEncoder.encode(best.replace(" ", "_"), "UTF-8")
                    val (sumBody, sumErr) = httpGetDetailed("https://en.wikipedia.org/api/rest_v1/page/summary/$slug", 7000)
                    if (sumErr.isNotBlank()) errCollector?.add(sumErr)
                    if (sumBody.isNotBlank()) {
                        val ext = org.json.JSONObject(sumBody).optString("extract", "").trim()
                        if (ext.length > 25) return ext.take(360)
                    }
                }
            }
        } catch (e: Exception) { errCollector?.add("wiki-search ${e.message ?: "err"}") }
        return ""
    }

    private val CONV_PREFS = "igris_conv_mem"
    private val CONV_TTL_MS = 180_000L
    private val CONV_MAX_TURNS = 8

    private data class ConvIntent(val intent: String, val entity: String = "", val timeHint: String = "today")

    private fun readConvMem(): org.json.JSONObject {
        val sp = getSharedPreferences(CONV_PREFS, MODE_PRIVATE)
        val raw = sp.getString("state", "") ?: ""
        val now = System.currentTimeMillis()
        if (raw.isNotBlank()) {
            try {
                val o = org.json.JSONObject(raw)
                val lastTs = o.optLong("lastTs", 0L)
                if (now - lastTs <= CONV_TTL_MS) return o
            } catch (_: Exception) {}
        }
        return org.json.JSONObject()
            .put("turns", org.json.JSONArray())
            .put("lastIntent", "")
            .put("lastEntity", "")
            .put("lastTs", 0L)
    }

    private fun saveConvMem(o: org.json.JSONObject) {
        try {
            getSharedPreferences(CONV_PREFS, MODE_PRIVATE).edit().putString("state", o.toString()).apply()
        } catch (_: Exception) {}
    }

    private fun resetConvMem() {
        try {
            getSharedPreferences(CONV_PREFS, MODE_PRIVATE).edit().remove("state").apply()
        } catch (_: Exception) {}
    }

    private fun recordConvTurn(userText: String, assistantText: String, intent: String? = null, entity: String? = null) {
        try {
            val now = System.currentTimeMillis()
            val o = readConvMem()
            val turns = o.optJSONArray("turns") ?: org.json.JSONArray()
            if (userText.isNotBlank()) {
                turns.put(org.json.JSONObject().put("role", "user").put("content", userText.trim().take(280)).put("ts", now))
            }
            if (assistantText.isNotBlank()) {
                turns.put(org.json.JSONObject().put("role", "assistant").put("content", assistantText.trim().take(360)).put("ts", now))
            }
            val trimmed = org.json.JSONArray()
            val start = (turns.length() - CONV_MAX_TURNS).coerceAtLeast(0)
            for (i in start until turns.length()) trimmed.put(turns.getJSONObject(i))
            o.put("turns", trimmed)
            o.put("lastTs", now)
            if (intent != null) o.put("lastIntent", intent)
            if (entity != null) o.put("lastEntity", entity)
            saveConvMem(o)
        } catch (_: Exception) {}
    }

    private fun buildGroqMessages(sysPrompt: String, currentUserMsg: String): org.json.JSONArray {
        val arr = org.json.JSONArray()
        arr.put(org.json.JSONObject().put("role", "system").put("content", sysPrompt))
        val o = readConvMem()
        val turns = o.optJSONArray("turns") ?: org.json.JSONArray()
        val start = (turns.length() - 6).coerceAtLeast(0)
        for (i in start until turns.length()) {
            val t = turns.optJSONObject(i) ?: continue
            val role = t.optString("role", "")
            val content = t.optString("content", "")
            if ((role == "user" || role == "assistant") && content.isNotBlank()) {
                arr.put(org.json.JSONObject().put("role", role).put("content", content))
            }
        }
        arr.put(org.json.JSONObject().put("role", "user").put("content", currentUserMsg))
        return arr
    }

    private fun isResetChatCmd(raw: String): Boolean =
        Regex("^(?:reset(?:\\s+chat|\\s+context|\\s+memory)?|new\\s+chat|nayi\\s+baat|fresh\\s+start|chat\\s+reset|clear\\s+chat|naya\\s+topic)\\b", RegexOption.IGNORE_CASE)
            .containsMatchIn(raw.trim())

    private fun extractWeatherCityAndTime(rawCmd: String, fallbackCity: String = "Pune"): Pair<String, String> {
        val lc = rawCmd.lowercase(Locale.ROOT).trim()
        val timeHint = when {
            Regex("\\b(kal|tomorrow)\\b").containsMatchIn(lc) -> "tomorrow"
            Regex("\\b(aaj\\s+raat|aaj\\s+rat|tonight|shaam)\\b").containsMatchIn(lc) -> "tonight"
            else -> "today"
        }
        val strippedMeta = lc.replace(Regex("\\b(?:ke|ki|ka)?\\s*ba+re\\s*(?:me|mein)\\b"), " ")
        val prepMatch = Regex("\\b(?:in|at|for|me|mein|of)\\s+([a-z][a-z\\s]{1,22})", RegexOption.IGNORE_CASE).find(strippedMeta)
        val preKaMatch = Regex("^([a-z][a-z\\s]{1,22}?)\\s+(?:ka|ki|ke)\\s+(?:weather|mausam|mosam|temp|temperature|forecast|haal|hal)", RegexOption.IGNORE_CASE).find(strippedMeta)
        val rawCandidate = preKaMatch?.groupValues?.get(1)
            ?: prepMatch?.groupValues?.get(1)
            ?: strippedMeta
        val cleaned = rawCandidate
            .replace(Regex("\\b(weather|mausam|mosam|temperature|temp|forecast|barish|rain|garmi|thandi|humidity|today|tomorrow|tonight|aaj|kal|raat|rat|shaam|kaisa|kaisi|kitna|hai|hoga|kya|batao|btao|dikhao|ka|ki|ke|in|at|me|mein|for|of|aur|and|ab|bare|baare|please|pls|bhai|boss|igris|arise)\\b"), " ")
            .replace(Regex("(मौसम|हवामान|आज|कल|बारिश|तापमान|कैसा|है|बताओ)"), " ")
            .replace(Regex("[^a-z\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val city = if (cleaned.length >= 2 && cleaned.split(" ").size <= 2) cleaned else fallbackCity
        return city to timeHint
    }

    private fun extractNewsTopicOrb(rawCmd: String): String {
        val lc = rawCmd.lowercase(Locale.ROOT).trim()
        val known = Regex("\\b(sports|cricket|ipl|football|tech|technology|business|finance|world|india|science|entertainment|bollywood|politics|health|stocks?|market|crypto|gaming|ai|auto|education)\\b")
            .find(lc)?.value
        if (!known.isNullOrBlank()) return known
        return lc
            .replace(Regex("\\b(mujhe|muje|aaj|latest|taza|taaza|breaking|top|batao|btao|sunao|dikhao|do|de|please|pls|ki|ka|ke|in|of|the|about|aur|and|ab|news|khabar|khabre|samachar|headlines?)\\b"), " ")
            .replace(Regex("(न्यूज़|न्यूज|खबर|खबरें|समाचार|बातम्या|आज|की|का|के|ताजा|बताओ|सुनाओ)"), " ")
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun resolveConvIntent(rawCmd: String): ConvIntent? {
        val raw = rawCmd.trim()
        if (raw.isBlank()) return null
        val lc = raw.lowercase(Locale.ROOT)
        val mem = readConvMem()
        val lastIntent = mem.optString("lastIntent", "")
        val lastEntity = mem.optString("lastEntity", "")
        val wordCount = lc.split(Regex("\\s+")).filter { it.isNotBlank() }.size

        if (Regex("(\\b(weather|mausam|mosam|temperature|temp|forecast|barish|rain|garmi|thandi|humidity)\\b|मौसम|हवामान|बारिश|तापमान)").containsMatchIn(lc)) {
            val fb = if (lastIntent == "weather" && lastEntity.isNotBlank()) lastEntity else "Pune"
            val (city, tHint) = extractWeatherCityAndTime(raw, fb)
            return ConvIntent("weather", city, tHint)
        }
        if (Regex("(\\b(news|khabar|khabre|samachar|headlines?)\\b|न्यूज़|न्यूज|खबर|खबरें|समाचार|बातम्या)").containsMatchIn(lc)) {
            return ConvIntent("news", extractNewsTopicOrb(raw), "today")
        }

        // Follow-up carryover requires fresh memory (readConvMem enforces 3-min TTL) & short non-Q&A/non-action phrase
        if (lastIntent.isBlank() || wordCount > 5) return null
        val isExplicitQaOrAction = Regex("(\\b(kahan|kaha|kaun|kya\\s+hai|kaise|kyun|kab|who|what|where|when|why|how|define|meaning|history|wiki|wikipedia|search|google|explain|difference|story|joke|shayari|code|script|ke\\s+bare|ke\\s+baare|bare\\s+me|baare\\s+me|about|capital|founder|population|distance|price|recipe|open|launch|start|play|call|dial|message|msg|send|whatsapp|youtube|instagram|chrome|camera|torch|flash|volume|brightness|alarm|timer|reminder|task|battery|wifi|bluetooth|mute|unmute|silent|pc|computer|laptop|screenshot|lock|sleep|chess|bug|debug|github|update|backup|restore|missed|settings?|stop|ruk|ruko|chup|bye|band|kholo|bajao|chalao|bhejo)\\b|कौन|कहाँ|कहां|क्या|कैसे|क्यों|कब|बारे|खोलो|बजाओ|कॉल|मैसेज|बंद|चालू)").containsMatchIn(lc)
        if (isExplicitQaOrAction) return null

        val metaReject = setOf(
            "us", "uske", "uska", "uski", "iska", "iske", "iski", "ye", "yeh", "wo", "woh", "wohi", "yahi",
            "short", "hindi", "english", "detail", "details", "aur", "more", "same", "next", "pichla", "last",
            "dobara", "phir", "again", "ok", "okay", "haan", "nahi", "ha", "na", "thanks", "thank", "shukriya",
            "good", "nice", "cool", "badhiya", "sahi", "mast", "theek", "thik", "yes", "no", "hello", "hi", "hey",
            "bhai", "boss", "igris", "arise", "batao", "btao", "dikhao", "bolo", "ka", "ki", "ke", "me", "mein", "bhi", "wala",
            "kya", "kaisa", "kaisi", "kitna", "haan", "acha", "achha", "accha", "hmm", "hm", "please", "pls", "zara"
        )

        if (lastIntent == "weather") {
            if (Regex("^(kal|tomorrow|aaj\\s+raat|aaj\\s+rat|tonight|parso|shaam|evening|subah|morning|dopahar)(\\s+ka|\\s+ki)?(\\s+(batao|btao|dikhao|kaisa|hoga|hai))?[?!.]*$").containsMatchIn(lc)) {
                val tHint = if (lc.contains("kal") || lc.contains("tomorrow")) "tomorrow" else if (lc.contains("raat") || lc.contains("rat") || lc.contains("tonight") || lc.contains("shaam")) "tonight" else "today"
                return ConvIntent("weather", lastEntity.ifBlank { "Pune" }, tHint)
            }
            val mA = Regex("^(?:aur|and|ab|then|phir)\\s+([a-z][a-z\\s]{1,22}?)(?:\\s+(?:ka|ki|ke|me|mein|batao|btao|dikhao|bolo|wala|bhi))?[?!.]*$").find(lc)
            val mB = Regex("^([a-z][a-z\\s]{1,22}?)\\s+(?:ka|ki|ke|me|mein)(?:\\s+(?:batao|btao|dikhao|kaisa|haal|hal|bhi|wala))?[?!.]*$").find(lc)
            val mC = Regex("^([a-z][a-z\\s]{1,20}?)\\s*(?:batao|btao|dikhao|\\?)$").find(lc)
            // Also allow bare 1-2 word city names (e.g. "nashik", "navi mumbai") when previous turn was weather
            val mBare = Regex("^([a-z][a-z\\s]{1,22})[?!.]*$").find(lc)
            val cand = (mA?.groupValues?.get(1) ?: mB?.groupValues?.get(1) ?: mC?.groupValues?.get(1) ?: mBare?.groupValues?.get(1) ?: "")
                .replace(Regex("\\b(aur|and|ab|phir|bhai|boss|igris|arise|please|pls|ka|ki|ke|me|mein|bhi|batao|btao|dikhao|bolo|wala|kaisa|hai|zara)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (cand.length >= 2 && cand.split(" ").size <= 2 && cand.split(" ").none { it in metaReject }) {
                return ConvIntent("weather", cand, "today")
            }
        }

        if (lastIntent == "news") {
            val knownTopic = Regex("\\b(sports|cricket|ipl|football|tech|technology|business|finance|world|india|science|entertainment|bollywood|politics|health|stocks?|market|crypto|gaming|ai|auto|education)\\b")
                .find(lc)?.value
            if (!knownTopic.isNullOrBlank()) {
                return ConvIntent("news", knownTopic, "today")
            }
            val mA = Regex("^(?:aur|and|ab|then|phir)\\s+([a-z][a-z\\s]{1,22}?)(?:\\s+(?:ka|ki|ke|batao|btao|dikhao|bhi))?[?!.]*$").find(lc)
            val mB = Regex("^([a-z][a-z\\s]{1,22}?)\\s+(?:ka|ki|ke)(?:\\s+(?:batao|btao|dikhao|bhi))?[?!.]*$").find(lc)
            val cand = (mA?.groupValues?.get(1) ?: mB?.groupValues?.get(1) ?: "")
                .replace(Regex("\\b(aur|and|ab|phir|bhai|boss|igris|arise|please|pls|ka|ki|ke|me|mein|bhi|batao|btao|dikhao|bolo|wala)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (cand.length >= 3 && cand.split(" ").size <= 2 && cand.split(" ").none { it in metaReject }) {
                return ConvIntent("news", cand, "today")
            }
        }
        return null
    }

    private data class WeatherResult(val ok: Boolean, val text: String, val city: String, val error: String = "")

    private fun fetchWeatherDetailed(rawCmd: String, explicitCity: String = "", timeHint: String = "today"): WeatherResult {
        val candidateCity = explicitCity.ifBlank { extractWeatherCityAndTime(rawCmd).first }
            .replace(Regex("[^A-Za-z\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        var lat = 18.5204
        var lon = 73.8567
        var label = candidateCity.ifBlank { "Pune" }
        var geoErr = ""

        if (candidateCity.length >= 2) {
            val enc = java.net.URLEncoder.encode(candidateCity, "UTF-8")
            val geoUrl = "https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=en&format=json"
            var gBody = ""
            for (attempt in 1..2) {
                val (b, e) = httpGetDetailed(geoUrl, 8000)
                if (b.isNotBlank()) {
                    gBody = b
                    geoErr = ""
                    break
                }
                geoErr = e
                if (attempt == 1) {
                    try { Thread.sleep(250L) } catch (_: Exception) {}
                }
            }
            if (gBody.isBlank()) {
                try { logVoiceToBug("ORB_WEATHER_ERR", "geo($candidateCity): $geoErr") } catch (_: Exception) {}
                return WeatherResult(false, "", candidateCity, "geo:$geoErr")
            }
            try {
                val res = org.json.JSONObject(gBody).optJSONArray("results")?.optJSONObject(0)
                if (res != null) {
                    lat = res.optDouble("latitude", lat)
                    lon = res.optDouble("longitude", lon)
                    label = res.optString("name", candidateCity)
                } else {
                    try { logVoiceToBug("ORB_WEATHER_ERR", "geo-empty($candidateCity)") } catch (_: Exception) {}
                    return WeatherResult(false, "", candidateCity, "geo:not_found")
                }
            } catch (e: Exception) {
                val msg = "geo-parse(${candidateCity}): ${e.message ?: "err"}"
                try { logVoiceToBug("ORB_WEATHER_ERR", msg) } catch (_: Exception) {}
                return WeatherResult(false, "", candidateCity, msg)
            }
        }

        val wUrl = if (timeHint == "tomorrow") {
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max&forecast_days=2&timezone=Asia%2FKolkata"
        } else {
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,relative_humidity_2m,wind_speed_10m&timezone=Asia%2FKolkata"
        }
        val (wBody, wErr) = httpGetDetailed(wUrl, 8000)
        if (wBody.isBlank()) {
            try { logVoiceToBug("ORB_WEATHER_ERR", "forecast($label): $wErr") } catch (_: Exception) {}
            return WeatherResult(false, "", label, "forecast:$wErr")
        }
        return try {
            if (timeHint == "tomorrow") {
                val d = org.json.JSONObject(wBody).optJSONObject("daily")
                    ?: return WeatherResult(false, "", label, "forecast:missing_daily")
                val maxArr = d.optJSONArray("temperature_2m_max")
                val minArr = d.optJSONArray("temperature_2m_min")
                val rainArr = d.optJSONArray("precipitation_probability_max")
                val tMax = Math.round(maxArr?.optDouble(1, 0.0) ?: 0.0)
                val tMin = Math.round(minArr?.optDouble(1, 0.0) ?: 0.0)
                val rain = rainArr?.optInt(1, 0) ?: 0
                WeatherResult(true, "$label me kal temp $tMin°C se $tMax°C rahega, barish chance $rain%.", label)
            } else {
                val cur = org.json.JSONObject(wBody).optJSONObject("current")
                    ?: return WeatherResult(false, "", label, "forecast:missing_current")
                val temp = Math.round(cur.optDouble("temperature_2m", 0.0))
                val hum = cur.optInt("relative_humidity_2m", 0)
                val wind = Math.round(cur.optDouble("wind_speed_10m", 0.0))
                val whenWord = if (timeHint == "tonight") "aaj raat" else "abhi"
                WeatherResult(true, "$label me $whenWord $temp°C hai, humidity $hum%, hawa $wind km/h chal rahi hai.", label)
            }
        } catch (e: Exception) {
            val msg = "forecast-parse($label): ${e.message ?: "err"}"
            try { logVoiceToBug("ORB_WEATHER_ERR", msg) } catch (_: Exception) {}
            WeatherResult(false, "", label, msg)
        }
    }

    private fun fetchWeatherReply(rawCmd: String, explicitCity: String = "", timeHint: String = "today"): Pair<String, String> {
        val wr = fetchWeatherDetailed(rawCmd, explicitCity, timeHint)
        return if (wr.ok) {
            wr.text to wr.city
        } else {
            val reason = wr.error.ifBlank { "unknown" }
            val friendly = if (reason == "geo:not_found") {
                "${wr.city} ka weather location nahi mila boss."
            } else {
                "${wr.city} weather fail hua ($reason)."
            }
            friendly to wr.city
        }
    }

    private fun fetchNewsReply(topic: String = ""): String {
        val rssUrl = if (topic.isNotBlank()) {
            val enc = java.net.URLEncoder.encode(topic, "UTF-8")
            "https://news.google.com/rss/search?q=$enc&hl=en-IN&gl=IN&ceid=IN:en"
        } else {
            "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en"
        }
        val (xml, err) = httpGetDetailed(rssUrl, 8000)
        if (xml.isBlank()) {
            try { logVoiceToBug("ORB_NEWS_ERR", err.ifBlank { "empty" }) } catch (_: Exception) {}
            return "News fetch fail hua (${err.ifBlank { "empty" }})."
        }
        return try {
            val titles = Regex("<item>[\\s\\S]*?<title>(?:<!\\[CDATA\\[)?([^<]+?)(?:\\]\\]>)?</title>")
                .findAll(xml)
                .map { it.groupValues[1].replace("&amp;", "&").replace("&#39;", "'").replace("&quot;", "\"").trim() }
                .filter { it.length > 8 && !it.equals("Google News", true) }
                .take(3)
                .toList()
            val head = if (topic.isNotBlank()) "$topic news: " else "Top news: "
            if (titles.isEmpty()) "Abhi ${if (topic.isNotBlank()) "$topic " else ""}news headlines nahi mil payin."
            else head + titles.mapIndexed { i, t -> "${i + 1}. $t" }.joinToString(" | ")
        } catch (e: Exception) {
            try { logVoiceToBug("ORB_NEWS_ERR", "parse: ${e.message ?: "err"}") } catch (_: Exception) {}
            "News parse error (${e.message ?: "err"})."
        }
    }

    private fun answerGeneralQueryLocked(cmd: String) {
        setOrbState(GoldenOrbView.OrbState.THINKING)
        runOnUiThread { statusTv.text = "Dhoondh raha hoon..." }
        Thread {
            val diagErrors = mutableListOf<String>()
            val resolved = resolveConvIntent(cmd)
            var effectiveQuery = cmd
            if (resolved?.intent == "weather") {
                val wr = fetchWeatherDetailed(cmd, resolved.entity, resolved.timeHint)
                if (wr.ok) {
                    recordConvTurn(cmd, wr.text, intent = "weather", entity = wr.city)
                    try { logVoiceToBug("ORB_WEATHER", "${wr.city} -> ${wr.text.take(80)}") } catch (_: Exception) {}
                    replyAndFollowUp(wr.text)
                    return@Thread
                }
                // Record exact Open-Meteo error and fall back gracefully: Wikipedia -> Groq
                diagErrors.add(wr.error)
                effectiveQuery = "${resolved.entity} weather"
            }
            if (resolved?.intent == "news") {
                val reply = fetchNewsReply(resolved.entity)
                recordConvTurn(cmd, reply, intent = "news", entity = resolved.entity)
                try { logVoiceToBug("ORB_NEWS", "${resolved.entity.ifBlank { "top" }} -> ${reply.take(80)}") } catch (_: Exception) {}
                replyAndFollowUp(reply)
                return@Thread
            }
            val webErrs = mutableListOf<String>()
            val webInfo = try {
                fetchLiveWebSummary(if (resolved?.intent == "weather") resolved.entity else effectiveQuery, webErrs)
            } catch (_: Exception) { "" }
            if (webErrs.isNotEmpty()) {
                val joined = webErrs.joinToString("; ").take(140)
                diagErrors.add(joined)
                try { logVoiceToBug("ORB_WEB_ERR", joined) } catch (_: Exception) {}
            }
            val groqKey = readOrbGroqKey()
            var ans = ""
            var groqErr = ""
            if (groqKey.startsWith("gsk_") && groqKey.length >= 25) {
                try {
                    val sys = "You are IGRIS, a natural, warm Hinglish voice assistant. Keep replies short (1-2 crisp human-style sentences, <= 260 chars). Continue the ongoing conversation naturally from prior turns instead of repeating boilerplate or writing essays. Never reveal secrets." +
                        if (webInfo.isNotBlank()) "\nLive web context: $webInfo" else ""
                    val messages = buildGroqMessages(sys, effectiveQuery)
                    val queue = discoverGroqModels(groqKey, false).toMutableList()
                    var refreshed = false
                    if (queue.isEmpty()) {
                        refreshed = true
                        queue.addAll(discoverGroqModels(groqKey, true))
                    }
                    if (queue.isEmpty()) {
                        groqErr = "groq:no_active_models"
                    }
                    val tried = mutableSetOf<String>()
                    while (tried.size < 3 && queue.isNotEmpty() && ans.isBlank()) {
                        val mdl = queue.removeAt(0)
                        if (mdl.isBlank() || !tried.add(mdl)) continue
                        val payload = org.json.JSONObject().apply {
                            put("model", mdl)
                            put("temperature", 0.4)
                            put("max_tokens", 160)
                            put("messages", messages)
                        }.toString()
                        val conn = (java.net.URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 8000
                            readTimeout = 12000
                            setRequestProperty("User-Agent", ORB_USER_AGENT)
                            setRequestProperty("Authorization", "Bearer $groqKey")
                            setRequestProperty("Content-Type", "application/json")
                        }
                        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                        conn.disconnect()
                        if (code in 200..299) {
                            ans = org.json.JSONObject(body)
                                .getJSONArray("choices").getJSONObject(0)
                                .getJSONObject("message").getString("content").trim()
                            groqErr = ""
                            saveCachedGroqModels(groqKey, mdl, listOf(mdl) + queue)
                            break
                        }
                        groqErr = "groq($mdl) HTTP $code"
                        try { logVoiceToBug("ORB_LOCK_AI_ERR", "$groqErr: ${body.take(80)}") } catch (_: Exception) {}
                        if (code == 401 || code == 403) break
                        if ((code == 404 || body.contains("model_not_found", true) || body.contains("model_decommissioned", true)) && !refreshed) {
                            refreshed = true
                            clearCachedGroqModels()
                            discoverGroqModels(groqKey, true).forEach { if (it !in tried && it !in queue) queue.add(it) }
                        }
                    }
                } catch (e: Exception) {
                    groqErr = "groq ${e.javaClass.simpleName}: ${e.message ?: "err"}"
                    try { logVoiceToBug("ORB_LOCK_AI_ERR", groqErr.take(120)) } catch (_: Exception) {}
                }
            } else {
                groqErr = "groq:key_missing"
            }
            if (groqErr.isNotBlank()) diagErrors.add(groqErr)

            val finalReply = when {
                ans.isNotBlank() -> ans.take(380)
                webInfo.isNotBlank() -> webInfo.take(360)
                else -> {
                    val summary = diagErrors.filter { it.isNotBlank() }.take(2).joinToString(" | ").take(90)
                    try { logVoiceToBug("ORB_LOCK_FAIL", "q=\"${cmd.take(40)}\" -> ${diagErrors.joinToString(" | ").take(180)}") } catch (_: Exception) {}
                    if (summary.isNotBlank()) "Boss, jawab nahi mil paya ($summary)."
                    else "Boss, abhi jawab nahi mil paya. Ek baar phir puchho."
                }
            }
            if (ans.isNotBlank() || webInfo.isNotBlank()) {
                val saveIntent = if (resolved?.intent == "weather") "weather" else "qa"
                val saveEntity = if (resolved?.intent == "weather") resolved.entity else ""
                recordConvTurn(cmd, finalReply, intent = saveIntent, entity = saveEntity)
            }
            try { logVoiceToBug("ORB_LOCK_QA", finalReply.take(100)) } catch (_: Exception) {}
            replyAndFollowUp(finalReply)
        }.start()
    }

    private fun openAppByKey(key: String): Boolean {
        val pkgs = when (key.lowercase(Locale.ROOT).trim()) {
            "whatsapp" -> listOf("com.whatsapp", "com.whatsapp.w4b")
            "instagram" -> listOf("com.instagram.android")
            "youtube" -> listOf("com.google.android.youtube")
            "telegram" -> listOf("org.telegram.messenger")
            "chrome" -> listOf("com.android.chrome")
            "maps" -> listOf("com.google.android.apps.maps")
            "settings" -> listOf("com.android.settings")
            "dialer", "phone" -> return try {
                startActivity(Intent(Intent.ACTION_DIAL).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                true
            } catch (_: Exception) { false }
            else -> emptyList()
        }
        for (pkg in pkgs) {
            val li = packageManager.getLaunchIntentForPackage(pkg)
            if (li != null) {
                return try {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(li)
                    true
                } catch (_: Exception) { false }
            }
        }
        return false
    }

    private fun getGroqModelPrefs() = getSharedPreferences("igris_groq_prefs", android.content.Context.MODE_PRIVATE)

    private fun readCachedGroqModels(groqKey: String): List<String> {
        val prefs = getGroqModelPrefs()
        val tail = groqKey.takeLast(6)
        val savedTail = prefs.getString("key_tail", "") ?: ""
        val ts = prefs.getLong("ts", 0L)
        val ttl = 24L * 60L * 60L * 1000L
        if (savedTail != tail || (System.currentTimeMillis() - ts) >= ttl) return emptyList()
        val raw = prefs.getString("models", "") ?: ""
        return raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
    }

    private fun saveCachedGroqModels(groqKey: String, preferred: String, models: List<String>) {
        val ordered = (listOf(preferred) + models).filter { it.isNotBlank() }.distinct()
        getGroqModelPrefs().edit()
            .putString("key_tail", groqKey.takeLast(6))
            .putLong("ts", System.currentTimeMillis())
            .putString("models", ordered.joinToString(","))
            .apply()
    }

    private fun clearCachedGroqModels() {
        getGroqModelPrefs().edit().clear().apply()
    }

    private fun discoverGroqModels(groqKey: String, forceRefresh: Boolean): List<String> {
        val cached = readCachedGroqModels(groqKey)
        if (!forceRefresh && cached.isNotEmpty()) return cached
        val excludeRe = Regex("whisper|tts|guard|embed|moderation|audio|playai|orpheus|rerank|safeguard", RegexOption.IGNORE_CASE)
        val prefsOrder = listOf(
            "llama-3.3-70b-versatile",
            "llama-3.1-8b-instant",
            "openai/gpt-oss-120b",
            "meta-llama/llama-4-scout-17b-16e-instruct",
            "qwen/qwen3-32b",
            "gemma2-9b-it"
        )
        return try {
            val conn = (java.net.URL("https://api.groq.com/openai/v1/models").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 6000
                readTimeout = 8000
                setRequestProperty("Authorization", "Bearer $groqKey")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) {
                try { logVoiceToBug("ORB_AI_ERR", "models HTTP $code: ${body.take(100)}") } catch (_: Exception) {}
                return cached
            }
            val data = org.json.JSONObject(body).optJSONArray("data") ?: return cached
            val ids = mutableListOf<String>()
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                if (m.has("active") && !m.optBoolean("active", true)) continue
                val id = m.optString("id", "").trim()
                if (id.isNotEmpty() && !excludeRe.containsMatchIn(id)) ids.add(id)
            }
            val ordered = ids.distinct().sortedBy { id ->
                val idx = prefsOrder.indexOf(id)
                when {
                    cached.firstOrNull() == id -> -1
                    idx >= 0 -> idx
                    else -> 999
                }
            }
            if (ordered.isNotEmpty()) saveCachedGroqModels(groqKey, ordered.first(), ordered)
            ordered
        } catch (e: Exception) {
            try { logVoiceToBug("ORB_AI_ERR", "models err: ${e.message ?: "err"}") } catch (_: Exception) {}
            cached
        }
    }

    private fun aiRouteWithGroq(cmd: String, groqKey: String) {
        aiRoutedOnce = true
        statusTv.text = "Soch raha hoon..."
        Thread {
            var dispatched = false
            try {
                val sysPrompt = "You are an intent router for an Android voice assistant in India (Hindi, Marathi, Hinglish, English). Output ONLY a single JSON object with one action: {\"action\":\"call\",\"target\":\"<contact name or number>\"} OR {\"action\":\"youtube_play\",\"query\":\"<topic/channel>\",\"latest\":true/false} OR {\"action\":\"torch\",\"on\":true/false} OR {\"action\":\"camera\"} OR {\"action\":\"battery\"} OR {\"action\":\"open_app\",\"app\":\"whatsapp|instagram|youtube|telegram|chrome|maps|settings|dialer\"} OR {\"action\":\"forward\"} for general chat, questions, web search, or unclear commands."
                val queue = discoverGroqModels(groqKey, false).toMutableList()
                var refreshed = false
                if (queue.isEmpty()) {
                    refreshed = true
                    queue.addAll(discoverGroqModels(groqKey, true))
                }
                val tried = mutableSetOf<String>()
                var okBody = ""
                var okModel = ""
                while (tried.size < 3 && queue.isNotEmpty()) {
                    val mdl = queue.removeAt(0)
                    if (mdl.isBlank() || !tried.add(mdl)) continue
                    val payload = org.json.JSONObject().apply {
                        put("model", mdl)
                        put("temperature", 0.0)
                        put("max_tokens", 120)
                        put("response_format", org.json.JSONObject().put("type", "json_object"))
                        put("messages", org.json.JSONArray()
                            .put(org.json.JSONObject().put("role", "system").put("content", sysPrompt))
                            .put(org.json.JSONObject().put("role", "user").put("content", cmd))
                        )
                    }.toString()
                    val conn = (java.net.URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 6000
                        readTimeout = 8000
                        setRequestProperty("Authorization", "Bearer $groqKey")
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                        ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                    conn.disconnect()
                    if (code in 200..299) {
                        okBody = body
                        okModel = mdl
                        saveCachedGroqModels(groqKey, mdl, listOf(mdl) + queue)
                        break
                    }
                    try { logVoiceToBug("ORB_AI_ERR", "HTTP $code ($mdl): ${body.take(120)}") } catch (_: Exception) {}
                    if (code == 401 || code == 403) break
                    if ((code == 404 || body.contains("model_not_found", true) || body.contains("model_decommissioned", true)) && !refreshed) {
                        refreshed = true
                        clearCachedGroqModels()
                        val fresh = discoverGroqModels(groqKey, true)
                        for (fm in fresh) {
                            if (fm !in tried && fm !in queue) queue.add(fm)
                        }
                    }
                }
                if (okBody.isNotEmpty()) {
                    val content = org.json.JSONObject(okBody)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
                        .trim()
                    val obj = org.json.JSONObject(content)
                    val act = obj.optString("action", "forward").lowercase(Locale.ROOT)
                    try { logVoiceToBug("ORB_AI", "[$okModel] $cmd -> $content") } catch (_: Exception) {}
                    when (act) {
                        "call" -> {
                            val tgt = obj.optString("target", "").trim()
                            if (tgt.length >= 2) {
                                dispatched = true
                                runOnUiThread { handleSpokenCommand("call $tgt") }
                            }
                        }
                        "youtube_play" -> {
                            val q = obj.optString("query", "").trim()
                            val lat = obj.optBoolean("latest", false)
                            if (q.length >= 2) {
                                dispatched = true
                                val rewritten = if (lat) "youtube latest video $q" else "youtube video $q"
                                runOnUiThread { handleSpokenCommand(rewritten) }
                            }
                        }
                        "torch" -> {
                            val on = obj.optBoolean("on", true)
                            dispatched = true
                            runOnUiThread { handleSpokenCommand(if (on) "torch on" else "torch off") }
                        }
                        "camera" -> {
                            dispatched = true
                            runOnUiThread { handleSpokenCommand("camera open") }
                        }
                        "battery" -> {
                            dispatched = true
                            runOnUiThread { handleSpokenCommand("battery") }
                        }
                        "open_app" -> {
                            val app = obj.optString("app", "").trim()
                            if (app.isNotBlank()) {
                                dispatched = true
                                runOnUiThread {
                                    if (openAppByKey(app)) {
                                        statusTv.text = "Opening $app..."
                                        handler.postDelayed({ finish() }, 500L)
                                    } else {
                                        forwardToMain(cmd)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                try { logVoiceToBug("ORB_AI_ERR", e.message ?: "err") } catch (_: Exception) {}
            }
            if (!dispatched) {
                runOnUiThread { forwardToMain(cmd) }
            }
        }.start()
    }

    private var orbTts: android.speech.tts.TextToSpeech? = null
    @Volatile private var orbTtsReady = false
    private var orbMediaPlayer: android.media.MediaPlayer? = null

    private fun getGroqTtsPrefs() = getSharedPreferences("igris_groq_tts_prefs_v2", android.content.Context.MODE_PRIVATE)

    private fun readOrbGroqKey(): String {
        return try {
            val raw = getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, android.content.Context.MODE_PRIVATE)
                .getString(IgrisReplyOverlayService.KEY_GROQ, "")?.trim().orEmpty()
            if (raw.startsWith("\"") && raw.endsWith("\"")) raw.trim('"') else raw.replace("\"", "").trim()
        } catch (_: Exception) { "" }
    }

    private fun discoverGroqTtsModels(groqKey: String): List<String> {
        val prefs = getGroqTtsPrefs()
        val tail = groqKey.takeLast(6)
        val now = System.currentTimeMillis()
        val ttl = 24L * 60L * 60L * 1000L
        if (prefs.getString("key_tail", "") == tail && (now - prefs.getLong("ts", 0L)) < ttl) {
            val cached = (prefs.getString("models", "") ?: "").split(",").map { it.trim() }.filter { it.isNotEmpty() }
            return cached
        }
        val includeRe = Regex("playai|orpheus|tts|speech", RegexOption.IGNORE_CASE)
        val excludeRe = Regex("whisper|transcribe|arabic|saudi", RegexOption.IGNORE_CASE)
        return try {
            val conn = (java.net.URL("https://api.groq.com/openai/v1/models").openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 7000
                setRequestProperty("Authorization", "Bearer $groqKey")
            }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            if (code !in 200..299) return emptyList()
            val data = org.json.JSONObject(body).optJSONArray("data") ?: return emptyList()
            val list = mutableListOf<String>()
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                if (m.has("active") && !m.optBoolean("active", true)) continue
                val id = m.optString("id", "").trim()
                if (id.isNotEmpty() && includeRe.containsMatchIn(id) && !excludeRe.containsMatchIn(id)) list.add(id)
            }
            val ordered = list.distinct().sortedBy {
                when {
                    it.contains("orpheus-v1-english", true) -> 0
                    it.contains("playai-tts", true) -> 1
                    it.contains("english", true) -> 2
                    else -> 3
                }
            }
            prefs.edit()
                .putString("key_tail", tail)
                .putLong("ts", now)
                .putString("models", ordered.joinToString(","))
                .apply()
            ordered
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun initOrbTts() {
        val listener = android.speech.tts.TextToSpeech.OnInitListener { st ->
            if (st == android.speech.tts.TextToSpeech.SUCCESS) {
                try {
                    orbTts?.let { engine ->
                        val picked = IgrisTtsHelper.applyDeepMaleProfile(
                            engine,
                            Locale("en", "IN"),
                            IgrisTtsHelper.DEEP_MALE_PITCH,
                            IgrisTtsHelper.NATURAL_RATE
                        )
                        try {
                            logVoiceToBug("ORB_TTS_VOICE", "Android voice=${picked?.name ?: "default"} pitch=${IgrisTtsHelper.DEEP_MALE_PITCH}")
                        } catch (_: Exception) {}
                    }
                    orbTtsReady = true
                } catch (_: Exception) {}
            }
        }
        try {
            orbTts = try {
                android.speech.tts.TextToSpeech(applicationContext, listener, "com.google.android.tts")
            } catch (_: Exception) {
                android.speech.tts.TextToSpeech(applicationContext, listener)
            }
        } catch (_: Exception) {}
    }

    private fun stopAllOrbAudio() {
        activeSpeechToken++
        watchdogRunnable?.let { handler.removeCallbacks(it) }
        watchdogRunnable = null
        try { orbTts?.stop() } catch (_: Exception) {}
        try {
            orbMediaPlayer?.let {
                if (it.isPlaying) it.stop()
                it.release()
            }
        } catch (_: Exception) {}
        orbMediaPlayer = null
    }

    private fun scheduleSpeechDone(token: Long, allowFollowUp: Boolean, onDone: (() -> Unit)?, delayMs: Long = 220L) {
        runOnUiThread {
            if (token != activeSpeechToken) return@runOnUiThread
            watchdogRunnable?.let { handler.removeCallbacks(it) }
            watchdogRunnable = null
            if (onDone != null) {
                onDone()
            } else if (allowFollowUp && !isFinishing) {
                handler.postDelayed({
                    if (token == activeSpeechToken && !isFinishing) startFollowUpListening()
                }, delayMs)
            } else if (!isFinishing) {
                setOrbState(GoldenOrbView.OrbState.IDLE)
            }
        }
    }

    private fun speakOrbFallback(text: String, token: Long, allowFollowUp: Boolean, onDone: (() -> Unit)?) {
        if (token != activeSpeechToken) return
        try {
            if (orbTtsReady && orbTts != null) {
                orbTts?.let { engine ->
                    val cur = try { engine.voice } catch (_: Exception) { null }
                    if (cur == null || IgrisTtsHelper.isFemaleVoice(cur.name, cur.features ?: emptySet())) {
                        IgrisTtsHelper.applyDeepMaleProfile(
                            engine,
                            Locale("en", "IN"),
                            IgrisTtsHelper.DEEP_MALE_PITCH,
                            IgrisTtsHelper.NATURAL_RATE
                        )
                    }
                }
                val fired = java.util.concurrent.atomic.AtomicBoolean(false)
                val uttId = "orb_${token}_${System.currentTimeMillis()}"
                orbTts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == uttId && fired.compareAndSet(false, true)) {
                            scheduleSpeechDone(token, allowFollowUp, onDone, 220L)
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (fired.compareAndSet(false, true)) {
                            scheduleSpeechDone(token, allowFollowUp, onDone, 220L)
                        }
                    }
                    override fun onError(id: String?, errorCode: Int) {
                        if (fired.compareAndSet(false, true)) {
                            scheduleSpeechDone(token, allowFollowUp, onDone, 220L)
                        }
                    }
                })
                val res = orbTts?.speak(text, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, uttId)
                if (res != android.speech.tts.TextToSpeech.SUCCESS && fired.compareAndSet(false, true)) {
                    scheduleSpeechDone(token, allowFollowUp, onDone, 500L)
                }
                return
            }
        } catch (_: Exception) {}
        scheduleSpeechDone(token, allowFollowUp, onDone, 1400L)
    }

    private fun playOrbAudioFile(out: java.io.File, token: Long, clean: String, allowFollowUp: Boolean, onDone: (() -> Unit)?): Boolean {
        return try {
            orbMediaPlayer?.release()
            val fired = java.util.concurrent.atomic.AtomicBoolean(false)
            orbMediaPlayer = android.media.MediaPlayer().apply {
                setDataSource(out.absolutePath)
                setOnCompletionListener { mp ->
                    try { mp.release() } catch (_: Exception) {}
                    if (orbMediaPlayer === mp) orbMediaPlayer = null
                    if (fired.compareAndSet(false, true)) scheduleSpeechDone(token, allowFollowUp, onDone, 220L)
                }
                setOnErrorListener { mp, _, _ ->
                    try { mp.release() } catch (_: Exception) {}
                    if (orbMediaPlayer === mp) orbMediaPlayer = null
                    if (fired.compareAndSet(false, true)) speakOrbFallback(clean, token, allowFollowUp, onDone)
                    true
                }
                prepare()
                start()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun speakOrb(text: String, allowFollowUp: Boolean = false, onDone: (() -> Unit)? = null) {
        val clean = text.replace(Regex("[*_`#•▸]+"), "").replace(Regex("\\s+"), " ").trim().take(400)
        if (clean.isEmpty()) {
            onDone?.invoke()
            return
        }
        stopAllOrbAudio()
        val token = activeSpeechToken
        setOrbState(GoldenOrbView.OrbState.SPEAKING)
        // Safety watchdog so follow-up/close never stalls if TTS engine hangs
        val maxWait = maxOf(4000L, clean.length * 110L)
        val wd = Runnable {
            if (token == activeSpeechToken) scheduleSpeechDone(token, allowFollowUp, onDone, 100L)
        }
        watchdogRunnable = wd
        handler.postDelayed(wd, maxWait)

        val engine = try { IgrisPcBridge.getVoiceEngine(this) } catch (_: Exception) { "auto" }
        if (engine == "android") {
            speakOrbFallback(clean, token, allowFollowUp, onDone)
            return
        }
        if (engine == "edge") {
            val edgeVoice = try { IgrisPcBridge.getEdgeTtsVoice(this) } catch (_: Exception) { "en-IN-PrabhatNeural" }
            Thread {
                val (mp3Bytes, _info) = try {
                    IgrisPcBridge.fetchEdgeTtsMp3(this, clean, edgeVoice, 2500)
                } catch (_: Exception) {
                    null to "error"
                }
                if (token != activeSpeechToken) return@Thread
                if (mp3Bytes != null && mp3Bytes.size > 256) {
                    try {
                        val out = java.io.File(cacheDir, "orb_edge_tts.mp3")
                        out.writeBytes(mp3Bytes)
                        runOnUiThread {
                            if (token != activeSpeechToken) return@runOnUiThread
                            if (!playOrbAudioFile(out, token, clean, allowFollowUp, onDone)) {
                                speakOrbFallback(clean, token, allowFollowUp, onDone)
                            }
                        }
                        return@Thread
                    } catch (_: Exception) {}
                }
                speakOrbGroqOrFallback(clean, token, allowFollowUp, onDone)
            }.start()
            return
        }
        speakOrbGroqOrFallback(clean, token, allowFollowUp, onDone)
    }

    private fun speakOrbGroqOrFallback(clean: String, token: Long = activeSpeechToken, allowFollowUp: Boolean = false, onDone: (() -> Unit)? = null) {
        if (token != activeSpeechToken) return
        val groqKey = readOrbGroqKey()
        val prefs = getGroqTtsPrefs()
        val now = System.currentTimeMillis()
        val inCooldown = groqKey.isNotEmpty() && prefs.getString("key_tail", "") == groqKey.takeLast(6) && now < prefs.getLong("cooldown_until", 0L)
        if (!groqKey.startsWith("gsk_") || inCooldown) {
            runOnUiThread { speakOrbFallback(clean, token, allowFollowUp, onDone) }
            return
        }
        Thread {
            var played = false
            try {
                val models = discoverGroqTtsModels(groqKey)
                val mdl = models.firstOrNull()
                if (mdl == null) {
                    prefs.edit()
                        .putString("key_tail", groqKey.takeLast(6))
                        .putLong("cooldown_until", now + 30L * 60L * 1000L)
                        .apply()
                    try { logVoiceToBug("ORB_TTS_INFO", "No active Groq TTS model — fallback Android TTS") } catch (_: Exception) {}
                } else {
                    val voiceName = if (mdl.contains("playai", true)) "Fritz-PlayAI" else "troy"
                    val payload = org.json.JSONObject().apply {
                        put("model", mdl)
                        put("input", clean)
                        put("voice", voiceName)
                        put("response_format", "wav")
                    }.toString()
                    val conn = (java.net.URL("https://api.groq.com/openai/v1/audio/speech").openConnection() as java.net.HttpURLConnection).apply {
                        requestMethod = "POST"
                        doOutput = true
                        connectTimeout = 6000
                        readTimeout = 12000
                        setRequestProperty("Authorization", "Bearer $groqKey")
                        setRequestProperty("Content-Type", "application/json")
                    }
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code in 200..299) {
                        val bytes = conn.inputStream.use { it.readBytes() }
                        conn.disconnect()
                        if (token != activeSpeechToken) return@Thread
                        if (bytes.size > 256) {
                            val out = java.io.File(cacheDir, "orb_groq_tts.wav")
                            out.writeBytes(bytes)
                            runOnUiThread {
                                if (token != activeSpeechToken) return@runOnUiThread
                                if (!playOrbAudioFile(out, token, clean, allowFollowUp, onDone)) {
                                    speakOrbFallback(clean, token, allowFollowUp, onDone)
                                }
                            }
                            played = true
                        }
                    } else {
                        val err = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                        conn.disconnect()
                        if (code in listOf(400, 401, 403, 404, 429)) {
                            prefs.edit()
                                .putString("key_tail", groqKey.takeLast(6))
                                .putLong("cooldown_until", now + 30L * 60L * 1000L)
                                .apply()
                        }
                        try { logVoiceToBug("ORB_TTS_INFO", "Groq TTS HTTP $code ($mdl) — fallback Android TTS: ${err.take(80)}") } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                try { logVoiceToBug("ORB_TTS_INFO", "Groq TTS err: ${e.message ?: "err"}") } catch (_: Exception) {}
            }
            if (!played && token == activeSpeechToken) runOnUiThread { speakOrbFallback(clean, token, allowFollowUp, onDone) }
        }.start()
    }

    private fun handleSpokenCommand(cmd: String) {
        handled = true
        stopRecognizer()
        handler.removeCallbacksAndMessages(null)
        statusTv.text = cmd
        val normCmd = normalizeVoiceCmd(cmd)
        val lcCmd = normCmd.lowercase(Locale.ROOT).trim()

        // 000. Instant stop/dismiss words (works on both lock screen & unlocked)
        if (isStopWord(normCmd)) {
            if (lcCmd == "chup" || lcCmd == "stop" || lcCmd == "ruk" || lcCmd == "ruko") {
                closeOrbSmoothly()
            } else {
                replyAndFollowUp("Okay boss.", allowFollowUp = false)
            }
            return
        }

        // 000a. Reset multi-turn conversation memory
        if (isResetChatCmd(normCmd)) {
            resetConvMem()
            replyAndFollowUp("Theek hai boss, nayi baat shuru karte hain.")
            return
        }

        // 000b. Self-contained Lock-Screen Mode (NEVER launches MainActivity!)
        if (isDeviceLocked()) {
            // Safe hardware controls allowed on lock screen
            val amLock = getSystemService(android.content.Context.AUDIO_SERVICE) as AudioManager
            if (lcCmd.contains("torch on") || lcCmd.contains("torch chalu") || (lcCmd.contains("torch") && lcCmd.contains("on"))) {
                val msg = try {
                    val cm = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                    cm.cameraIdList.firstOrNull()?.let { cm.setTorchMode(it, true) }
                    "Torch ON kar diya boss."
                } catch (e: Exception) { "Torch error: ${e.message}" }
                replyAndFollowUp(msg); return
            }
            if (lcCmd.contains("torch off") || lcCmd.contains("torch band") || (lcCmd.contains("torch") && lcCmd.contains("off"))) {
                val msg = try {
                    val cm = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                    cm.cameraIdList.firstOrNull()?.let { cm.setTorchMode(it, false) }
                    "Torch OFF kar diya boss."
                } catch (e: Exception) { "Torch error: ${e.message}" }
                replyAndFollowUp(msg); return
            }
            if (lcCmd.contains("volume badha") || lcCmd.contains("volume up") || lcCmd.contains("awaz tej") || lcCmd.contains("awaz badha") || lcCmd.contains("sound badha")) {
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0)
                replyAndFollowUp("Volume badha diya boss."); return
            }
            if (lcCmd.contains("volume kam") || lcCmd.contains("volume down") || lcCmd.contains("awaz kam") || lcCmd.contains("awaz dheemi") || lcCmd.contains("sound kam")) {
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0)
                replyAndFollowUp("Volume kam kar diya boss."); return
            }
            if (lcCmd.contains("unmute")) {
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                replyAndFollowUp("Unmute kar diya boss."); return
            }
            if (lcCmd.contains("mute") || (lcCmd.contains("silent") && !lcCmd.contains("status") && !lcCmd.contains("hai") && !lcCmd.contains("kya"))) {
                amLock.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                closeOrbSmoothly(); return
            }
            if (Regex("(next\\s+song|next\\s+track|agla\\s+gaana|agla\\s+song|skip\\s+song)").containsMatchIn(lcCmd)) {
                dispatchMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_NEXT)
                replyAndFollowUp("Next track."); return
            }
            if (Regex("(previous\\s+song|prev\\s+track|pichla\\s+gaana|pichla\\s+song)").containsMatchIn(lcCmd)) {
                dispatchMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                replyAndFollowUp("Previous track."); return
            }
            if (Regex("(pause|play\\s+music|music\\s+pause|gaana\\s+roko|gaana\\s+chalu|resume\\s+music|media\\s+play|media\\s+pause)").containsMatchIn(lcCmd)) {
                dispatchMediaKey(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                replyAndFollowUp("Media play pause toggled."); return
            }
            if (Regex("(dnd|do\\s+not\\s+disturb|silent\\s+status|ringer\\s+status|silent\\s+hai|silent\\s+mode\\s+kya|mute\\s+hai)").containsMatchIn(lcCmd)) {
                replyAndFollowUp(getDndSilentStatus()); return
            }
            // Time, Date, Battery
            if (lcCmd.contains("time") || lcCmd.contains("kitne baje") || lcCmd.contains("kiti vajle") || lcCmd.contains("समय")) {
                val tStr = java.text.SimpleDateFormat("h:mm a", Locale.US).format(java.util.Date())
                replyAndFollowUp("Abhi $tStr ho rahe hain boss."); return
            }
            if (lcCmd.contains("date") || lcCmd.contains("tarikh") || lcCmd.contains("tareekh") || lcCmd.contains("kaun sa din") || lcCmd.contains("तारीख")) {
                val dStr = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(java.util.Date())
                replyAndFollowUp("Aaj $dStr hai."); return
            }
            if (lcCmd.contains("battery") && !lcCmd.contains("pc") && !lcCmd.contains("laptop")) {
                val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
                val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                replyAndFollowUp("Phone battery $pct percent hai."); return
            }
            // Non-sensitive Tasks ("tasks dikhao" / "add task <x>")
            if (handleTasksLocked(cmd, normCmd)) return
            // Read-only Missed Calls summary (clear & callback are privacy-blocked below)
            if ((lcCmd.contains("missed call") || lcCmd.contains("kiska call aaya") || lcCmd.contains("kiska phone aaya")) &&
                !lcCmd.contains("clear") && !lcCmd.contains("saaf") && !lcCmd.contains("delete") && !lcCmd.contains("hata")) {
                val summary = IgrisCallAnnouncer.formatMissedCallsSummary(IgrisCallAnnouncer.getMissedCalls(this), 4)
                replyAndFollowUp(summary.replace("\n", ". ")); return
            }
            // Privacy Guard for sensitive data & app launches
            val privacyBlock = getPrivacyBlockReason(normCmd)
            if (privacyBlock != null) {
                try { logVoiceToBug("ORB_LOCK_PRIVACY", cmd.take(60)) } catch (_: Exception) {}
                replyAndFollowUp(privacyBlock); return
            }
            // Safe PC status & PC commands (clipboard & last message already blocked by privacy guard)
            if (IgrisPcBridge.handleIfPcCommand(this, cmd, normCmd) { pcReply ->
                    replyAndFollowUp(pcReply)
                }) {
                setOrbState(GoldenOrbView.OrbState.THINKING)
                statusTv.text = "PC se connect ho raha..."
                return
            }
            // General Q&A, Weather, News, live web info + dynamic Groq model
            answerGeneralQueryLocked(cmd)
            return
        }

        // 00c. Chess voice hint trigger ("best move kya hai")
        if (lcCmd.contains("best move") || lcCmd.contains("best chal") || lcCmd.contains("chess hint") || lcCmd.contains("agli chal kya")) {
            try {
                val ci = Intent(this, ChessOverlayService::class.java).apply {
                    action = ChessOverlayService.ACTION_VOICE_HINT
                }
                androidx.core.content.ContextCompat.startForegroundService(this, ci)
                statusTv.text = "Chess voice hint bhej diya..."
            } catch (_: Exception) {
                statusTv.text = "Chess overlay start karo pehle."
            }
            handler.postDelayed({ closeOrbSmoothly() }, 900L)
            return
        }

        // 00d. Morning Briefing Routine ("good morning igris", "morning briefing")
        run {
            val lcMb = normCmd.lowercase().trim()
            if (lcMb.contains("good morning") || lcMb.contains("morning briefing") || lcMb.contains("subah ki briefing")) {
                statusTv.text = "Morning briefing tayar ho rahi hai..."
                Thread {
                    val nowFmt = java.text.SimpleDateFormat("hh:mm a, EEEE dd MMMM", java.util.Locale("en", "IN")).format(java.util.Date())
                    val phoneBat = try {
                        val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
                        bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    } catch (_: Exception) { -1 }
                    val pending = try {
                        getSharedPreferences("igris_state", android.content.Context.MODE_PRIVATE).getInt("pending_tasks", -1)
                    } catch (_: Exception) { -1 }
                    val pcObj = try { IgrisPcBridge.fetchStatusQuick(this) } catch (_: Exception) { null }
                    val batStr = if (phoneBat >= 0) "Phone battery $phoneBat%." else "Phone battery unavailable."
                    val taskStr = when {
                        pending < 0 -> "Tasks sync ke liye ek baar app kholo."
                        pending == 0 -> "Koi pending task nahi hai."
                        pending == 1 -> "1 pending task hai."
                        else -> "$pending pending tasks hain."
                    }
                    val pcStr = if (pcObj != null) {
                        "PC online: CPU ${pcObj.optInt("cpu", 0)}%, RAM ${pcObj.optInt("ram", 0)}%, Battery ${pcObj.optInt("bat", 100)}%."
                    } else {
                        "PC abhi offline hai."
                    }
                    val msg = "Good morning boss! Abhi $nowFmt. $batStr $taskStr $pcStr"
                    runOnUiThread {
                        statusTv.text = msg
                        try { speakOrb(msg) } catch (_: Exception) {}
                        handler.postDelayed({ finish() }, 7200L)
                    }
                }.start()
                return
            }
        }
        // 00e. v165 Wi-Fi / USB PC Voice Bridge ("pc lock karo", "pc par youtube kholo", "pc ip 192.168.1.9")
        if (IgrisPcBridge.handleIfPcCommand(this, cmd, normCmd) { pcReply ->
                runOnUiThread {
                    statusTv.text = pcReply
                    try { speakOrb(pcReply) } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, if (pcReply.length > 70) 6500L else 3200L)
                }
            }) {
            statusTv.text = "PC se connect ho raha..."
            return
        }
        // 00e2. v167 Save / List / Delete Custom Nicknames by Voice ("bhau matlab Sanket", "save nickname bhau as Sanket")
        run {
            val nPrefs = getSharedPreferences("igris_nicknames", android.content.Context.MODE_PRIVATE)
            val lc = normCmd.lowercase().trim()
            val blockedNickKeys = setOf(
                "weather", "mausam", "mosam", "battery", "sky", "time", "date", "news",
                "phone", "mobile", "internet", "wifi", "today", "tomorrow", "kal", "aaj",
                "this", "that", "it", "he", "she", "they", "what", "who", "where", "when",
                "how", "why", "volume", "brightness", "screen", "pc", "laptop", "app"
            )
            // Require explicit save prefix when using "is"/"as"/"=" so "weather is nice" or "battery is low" never match
            val explicitSaveM = Regex("^(?:yaad\\s+rakhna|yaad\\s+rakho|save\\s+nickname|remember|nickname)\\s+([\\p{L}0-9_]+)\\s+(?:ka\\s+matlab|matlab|means|as|is|=)\\s+(.+)$").find(lc)
            val matlabSaveM = Regex("^([\\p{L}0-9_]+)\\s+(?:ka\\s+matlab|matlab)\\s+(.+)$").find(lc)
            val saveM = explicitSaveM ?: matlabSaveM
            val delM = Regex("^(?:forget|delete|remove|hatao)\\s+(?:nickname\\s+)?([\\p{L}0-9_]+)$").find(lc)
            if (lc.contains("list nickname") || lc.contains("nicknames dikhao") || lc.contains("saved nickname")) {
                val all = nPrefs.all
                val msg = if (all.isEmpty()) "Abhi koi nickname saved nahi hai boss."
                else "Saved nicknames: " + all.entries.joinToString(", ") { "${it.key} matlab ${it.value}" }
                statusTv.text = msg
                try { speakOrb(msg) } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 3600L)
                return
            } else if (delM != null && nPrefs.contains(delM.groupValues[1].trim())) {
                val nick = delM.groupValues[1].trim()
                nPrefs.edit().remove(nick).apply()
                val msg = "Done boss, $nick nickname hata diya."
                statusTv.text = msg
                try { speakOrb(msg) } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 2800L)
                return
            } else if (saveM != null && !lc.contains("kya") && !lc.contains("what") && !lc.contains("call") && !lc.contains("whatsapp")) {
                val nick = saveM.groupValues[1].trim()
                val real = saveM.groupValues[2].trim()
                if (nick.length >= 2 && real.length >= 2 && nick !in blockedNickKeys) {
                    nPrefs.edit().putString(nick, real).apply()
                    val msg = "Yaad rakh liya boss! $nick matlab $real."
                    statusTv.text = msg
                    try { speakOrb(msg) } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 3000L)
                    return
                }
            }
        }
        // 00f. v161 Follow-Up Memory ("dobara batao", "aur badhao")
        val ctxPrefs = getSharedPreferences("igris_last_ctx", android.content.Context.MODE_PRIVATE)
        if (normCmd.contains("dobara") || normCmd.contains("repeat") || normCmd.contains("phir se bolo") || normCmd.contains("fir se bolo") || normCmd.contains("पुन्हा सांग")) {
            val last = ctxPrefs.getString("last_reply", "") ?: ""
            val msg = if (last.isBlank()) "Pehle koi jawab nahi tha" else last
            statusTv.text = msg
            try { speakOrb(msg) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2800L)
            return
        }
        if (normCmd.contains("aur badha") || normCmd.contains("thoda aur badha")) {
            val am2 = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            am2.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
            am2.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, 0)
            statusTv.text = "Volume aur badha diya"
            try { speakOrb("Volume aur badha diya") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 900L)
            return
        }
        if (normCmd.contains("aur kam") || normCmd.contains("thoda aur kam")) {
            val am2 = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
            am2.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
            am2.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, 0)
            statusTv.text = "Volume aur kam kar diya"
            try { speakOrb("Volume aur kam kar diya") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 900L)
            return
        }

        // 00g. v162 Live Weather + News with multi-turn follow-up carryover (Open-Meteo + Google News RSS)
        val unlockedIntent = resolveConvIntent(cmd)
        if (unlockedIntent?.intent == "weather") {
            statusTv.text = "Weather check: ${unlockedIntent.entity}..."
            Thread {
                val (reply, cityLabel) = fetchWeatherReply(cmd, unlockedIntent.entity, unlockedIntent.timeHint)
                recordConvTurn(cmd, reply, intent = "weather", entity = cityLabel)
                ctxPrefs.edit().putString("last_reply", reply).apply()
                try { logVoiceToBug("ORB_WEATHER", "$cityLabel -> ${reply.take(80)}") } catch (_: Exception) {}
                runOnUiThread {
                    statusTv.text = reply
                    try { speakOrb(reply) } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 3500L)
                }
            }.start()
            return
        }

        // 00h. v162 Live News (India top or topic-filtered headlines)
        if (unlockedIntent?.intent == "news") {
            statusTv.text = if (unlockedIntent.entity.isNotBlank()) "${unlockedIntent.entity} headlines la raha hoon..." else "Headlines la raha hoon..."
            Thread {
                val reply = fetchNewsReply(unlockedIntent.entity)
                recordConvTurn(cmd, reply, intent = "news", entity = unlockedIntent.entity)
                ctxPrefs.edit().putString("last_reply", reply).apply()
                try { logVoiceToBug("ORB_NEWS", "${unlockedIntent.entity.ifBlank { "top" }} -> ${reply.take(80)}") } catch (_: Exception) {}
                runOnUiThread {
                    statusTv.text = reply
                    try { speakOrb(reply) } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 4800L)
                }
            }.start()
            return
        }

        // 00i. v163 Pre-filled WhatsApp Message ("pappa ko whatsapp karo main aa raha hoon")
        if (normCmd.contains("whatsapp") && (normCmd.contains("message") || normCmd.contains("msg") || normCmd.contains("karo") || normCmd.contains("bhej") || normCmd.contains("likh"))) {
            val wm = Regex("([\\p{L}]+)\\s+ko\\s+whatsapp\\s+(?:karo|message|msg|bhejo|likho)\\s+(.+)").find(normCmd)
                ?: Regex("whatsapp\\s+(?:par|pe)?\\s*([\\p{L}]+)\\s+ko\\s+(?:message|msg|bhejo|likho)\\s+(.+)").find(normCmd)
            val whoRaw = wm?.groupValues?.get(1)?.trim().orEmpty()
            val msgTxt = wm?.groupValues?.get(2)?.trim().orEmpty()
            if (whoRaw.length >= 2 && msgTxt.isNotBlank()) {
                val nPrefs = getSharedPreferences("igris_nicknames", android.content.Context.MODE_PRIVATE)
                val who = nPrefs.getString(whoRaw, whoRaw) ?: whoRaw
                val aliases = contactAliases(who)
                var num = ""
                var label = who
                try {
                    val cur = contentResolver.query(
                        android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
                        null, null, null
                    )
                    cur?.use { c ->
                        var best = 0
                        while (c.moveToNext()) {
                            val dn = (c.getString(0) ?: "").trim()
                            val n = (c.getString(1) ?: "").replace(Regex("[^0-9]"), "")
                            if (dn.isEmpty() || n.length < 10) continue
                            val dl = dn.lowercase(Locale.ROOT)
                            val sc = when {
                                aliases.any { dl == it } -> 100
                                aliases.any { dl.contains(it) } -> 80
                                else -> 0
                            }
                            if (sc > best) { best = sc; num = if (n.length == 10) "91$n" else n; label = dn }
                        }
                    }
                } catch (_: Exception) {}
                if (num.isNotBlank()) {
                    val encM = java.net.URLEncoder.encode(msgTxt, "UTF-8")
                    val wi = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://api.whatsapp.com/send?phone=$num&text=$encM")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    try {
                        startActivity(wi)
                        statusTv.text = "WhatsApp draft -> $label"
                        try { speakOrb("$label ke WhatsApp me message likh diya, send dabao") } catch (_: Exception) {}
                        try { logVoiceToBug("ORB_WA", "$label | $msgTxt") } catch (_: Exception) {}
                    } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 900L)
                    return
                }
            }
        }

        // 00j. Phone Contact Lookup ("rohit ka number kya hai", "number of papa")
        val contactLookupMatch =
            Regex("^(.+?)\\s+(?:ka|ki|ke|का|की|के)?\\s*(?:phone|mobile|contact|फोन|मोबाइल|कांटेक्ट)?\\s*(?:number|no\\.?|नंबर)\\s*(?:kya\\s+hai|batao|btao|dikhao|de|do|please|pls|क्या\\s+है|बताओ|दिखाओ)?[?!.,।]*$").find(normCmd)
                ?: Regex("^(?:what\\s+is\\s+|tell\\s+me\\s+|find\\s+|get\\s+|show\\s+)?(?:the\\s+)?(?:phone|mobile|contact)?\\s*(?:number|no\\.?)\\s+(?:of|for)\\s+(.+?)[?!.,।]*$").find(normCmd)
        val rawContactName = contactLookupMatch?.groupValues?.get(1)
            ?.replace(Regex("^(?:mujhe|muje|igris|arise|mera|meri|mere|my|please|pls)\\s+"), "")
            ?.replace(Regex("\\s+(?:ka|ki|ke|का|की|के)$"), "")
            ?.trim()
            .orEmpty()
        if (rawContactName.length >= 2 && !normCmd.contains("call ") && !normCmd.contains("dial ") && !normCmd.contains("whatsapp")) {
            val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                val msg = "Contacts permission ON karo, tabhi number dhoondh paunga."
                statusTv.text = msg
                try { speakOrb(msg) } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 2500L)
                return
            }
            val nPrefs = getSharedPreferences("igris_nicknames", android.content.Context.MODE_PRIVATE)
            val resolved = (nPrefs.getString(rawContactName, null) ?: nPrefs.getString(rawContactName.lowercase(Locale.ROOT), null) ?: rawContactName).trim()
            val aliases = (contactAliases(resolved) + contactAliases(rawContactName) + setOf(resolved.lowercase(Locale.ROOT), rawContactName.lowercase(Locale.ROOT))).filter { it.isNotBlank() }.toSet()
            var bestScore = 0
            var bestName = ""
            var bestNum = ""
            try {
                contentResolver.query(
                    android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    arrayOf(android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER),
                    null, null, null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val dn = (c.getString(0) ?: "").trim()
                        val num = (c.getString(1) ?: "").trim()
                        if (dn.isEmpty() || num.isEmpty()) continue
                        val dl = dn.lowercase(Locale.ROOT)
                        val sc = when {
                            aliases.any { dl == it } -> 100
                            aliases.any { Regex("\\b" + Regex.escape(it) + "\\b", RegexOption.IGNORE_CASE).containsMatchIn(dl) } -> 80
                            aliases.any { dl.contains(it) } -> 50
                            else -> 0
                        }
                        if (sc > bestScore) { bestScore = sc; bestName = dn; bestNum = num; if (bestScore == 100) break }
                    }
                }
            } catch (e: Exception) {
                try { logVoiceToBug("ORB_CONTACT_ERR", e.message ?: "err") } catch (_: Exception) {}
            }
            val reply = if (bestNum.isNotBlank()) "$bestName: $bestNum" else "'$resolved' contacts me nahi mila."
            val spokenReply = if (bestNum.isNotBlank()) {
                val digitsSpoken = bestNum.replace(Regex("[^0-9+]"), "").chunked(1).joinToString(" ")
                "$bestName ka number hai $digitsSpoken"
            } else {
                "$resolved contacts me nahi mila."
            }
            statusTv.text = reply
            try { speakOrb(spokenReply) } catch (_: Exception) {}
            try { logVoiceToBug("ORB_CONTACT", reply) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 4500L)
            return
        }

        // 00k. Missed Call Memory & Voice Callback
        if (normCmd.contains("missed call") && (normCmd.contains("clear") || normCmd.contains("saaf") || normCmd.contains("delete") || normCmd.contains("hata"))) {
            IgrisCallAnnouncer.clearMissedCalls(this)
            val msg = "Missed calls list clear kar di, sir."
            statusTv.text = msg
            try { speakOrb(msg) } catch (_: Exception) {}
            try { logVoiceToBug("ORB_MISSED", "cleared") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2000L)
            return
        }
        if (normCmd.contains("wapas call") || normCmd.contains("call back") || normCmd.contains("callback") || normCmd.contains("dubara call")) {
            val msg = IgrisCallAnnouncer.dialLastMissedCallback(this)
            statusTv.text = msg
            try { speakOrb(msg) } catch (_: Exception) {}
            try { logVoiceToBug("ORB_CALLBACK", msg.take(80)) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2400L)
            return
        }
        if (normCmd.contains("missed call") || normCmd.contains("kiska call aaya") || normCmd.contains("kiska phone aaya") || normCmd.contains("किसका कॉल आया")) {
            val summary = IgrisCallAnnouncer.formatMissedCallsSummary(IgrisCallAnnouncer.getMissedCalls(this), 5)
            statusTv.text = summary
            try { speakOrb(summary.replace("\n", ". ")) } catch (_: Exception) {}
            try { logVoiceToBug("ORB_MISSED", summary.take(100)) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 5000L)
            return
        }

        // 00e. Notification Reader ("koi naya message aaya hai kya?")
        if (normCmd.contains("notification") || normCmd.contains("naya message") || normCmd.contains("message aaya") || normCmd.contains("unread") || normCmd.contains("message check") || normCmd.contains("नवीन मेसेज") || normCmd.contains("नया मैसेज")) {
            if (!IgrisNotifListener.hasAccess(this)) {
                statusTv.text = "Notification access ON karo"
                try { speakOrb("Notification access allow kar do") } catch (_: Exception) {}
                try { startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 900L)
                return
            }
            val items = IgrisNotifListener.getSummary(3)
            if (items.isEmpty()) {
                statusTv.text = "Koi naya message nahi hai"
                try { speakOrb("Abhi koi naya message nahi hai") } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 1800L)
            } else {
                val msg = items.joinToString("\n")
                statusTv.text = msg
                try { speakOrb(items.joinToString(". ")) } catch (_: Exception) {}
                try { logVoiceToBug("ORB_NOTIF", "${items.size} read") } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 4500L)
            }
            return
        }

        // 00d. Instant Maps Navigation, Google Search & Offline App Open
        if (normCmd.contains("ka rasta") || normCmd.contains("maps par") || normCmd.contains("map par") || normCmd.contains("navigate to")) {
            val q = normCmd
                .replace(Regex("(maps par|map par|ka rasta batao|ka rasta dikhao|ka rasta|navigate to|dikhao|batao|kholo|open)"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (q.length >= 2) {
                try {
                    val enc = java.net.URLEncoder.encode(q, "UTF-8")
                    val mi = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=$enc")).apply {
                        setPackage("com.google.android.apps.maps")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(mi)
                    statusTv.text = "Maps: $q"
                    try { speakOrb("Maps par $q dikha raha hoon") } catch (_: Exception) {}
                    try { logVoiceToBug("ORB_MAPS", q) } catch (_: Exception) {}
                } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 600L)
                return
            }
        }
        if (normCmd.startsWith("google par ") || normCmd.startsWith("google pe ") || normCmd.startsWith("search google ")) {
            val q = normCmd
                .replace(Regex("^(google par|google pe|search google)"), "")
                .replace(Regex("\\b(search karo|search|dikhao|batao)\\b"), "")
                .replace(Regex("\\s+"), " ").trim()
            if (q.length >= 2) {
                try {
                    val enc = java.net.URLEncoder.encode(q, "UTF-8")
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.google.com/search?q=$enc")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    statusTv.text = "Google: $q"
                    try { speakOrb("Google par $q search kar raha hoon") } catch (_: Exception) {}
                    try { logVoiceToBug("ORB_SEARCH", q) } catch (_: Exception) {}
                } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 600L)
                return
            }
        }
        if (Regex("\\b(open|kholo|khol|chalu|start|launch)\\b").containsMatchIn(normCmd) || normCmd.contains("खोलो") || normCmd.contains("उघडा")) {
            val appKeys = listOf("whatsapp", "instagram", "telegram", "gpay", "phonepe", "paytm", "spotify", "chrome", "maps", "settings", "dialer")
            val hit = appKeys.firstOrNull { normCmd.contains(it) }
            if (hit != null && !normCmd.contains("video")) {
                if (openAppByKey(hit)) {
                    statusTv.text = "Opening $hit..."
                    try { speakOrb("$hit khol raha hoon") } catch (_: Exception) {}
                    try { logVoiceToBug("ORB_APP", hit) } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 500L)
                    return
                }
            }
        }

        // 00c. Personal Nickname Memory ("yaad rakho mera bhai rohit hai")
        val nickPrefs = getSharedPreferences("igris_nicknames", android.content.Context.MODE_PRIVATE)
        if (normCmd.contains("yaad rakho") || normCmd.contains("save nickname") || normCmd.contains("याद रखो")) {
            val nm = Regex("(?:yaad rakho|save nickname|याद रखो)\\s+(?:mera\\s+|meri\\s+|mere\\s+|my\\s+)?(\\S+)\\s+(?:ka naam\\s+|name\\s+|is\\s+)?([\\p{L}\\s]{2,24}?)(?:\\s+hai|\\s+आहे|$)").find(normCmd)
            val key = nm?.groupValues?.get(1)?.trim().orEmpty()
            val valName = nm?.groupValues?.get(2)?.trim().orEmpty()
            if (key.length >= 2 && valName.length >= 2) {
                nickPrefs.edit().putString(key, valName).apply()
                statusTv.text = "Saved: $key -> $valName"
                try { speakOrb("Yaad rakh liya, $key matlab $valName") } catch (_: Exception) {}
                try { logVoiceToBug("ORB_NICK", "$key=$valName") } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 1800L)
                return
            }
        }
        if (normCmd.contains("nicknames") || normCmd.contains("nickname dikhao") || normCmd.contains("kya yaad hai")) {
            val all = nickPrefs.all.entries.joinToString(", ") { "${it.key}=${it.value}" }
            val msg = if (all.isBlank()) "Koi nickname saved nahi hai" else all
            statusTv.text = msg
            try { speakOrb(if (all.isBlank()) "Abhi koi nickname saved nahi hai" else "Saved nicknames dikha diye") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2400L)
            return
        }

        // 00b. Voice Timer, Alarm & Quick Settings Panels
        if (normCmd.contains("timer") || normCmd.contains("टाइमर")) {
            val tm = Regex("(\\d+)\\s*(sec|second|seconds|s|min|minute|minutes|m|hr|hour|hours|ghanta|ghante|सेकंड|मिनट|घंटा)?").find(normCmd)
            val num = tm?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val unit = tm?.groupValues?.get(2) ?: "min"
            if (num > 0) {
                val secs = when {
                    unit.startsWith("s") || unit.contains("सेकंड") -> num
                    unit.startsWith("h") || unit.startsWith("ghant") || unit.contains("घंटा") -> num * 3600
                    else -> num * 60
                }
                val ti = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(android.provider.AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "IGRIS Timer")
                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(ti)
                    statusTv.text = "Timer set: $num $unit"
                    try { speakOrb("$num $unit ka timer laga diya") } catch (_: Exception) {}
                    try { logVoiceToBug("ORB_TIMER", "${num}${unit}") } catch (_: Exception) {}
                } catch (_: Exception) {
                    statusTv.text = "Clock app nahi mila"
                }
                handler.postDelayed({ finish() }, 900L)
                return
            }
        }
        if (normCmd.contains("alarm") || normCmd.contains("अलार्म")) {
            val am1 = Regex("(\\d{1,2})(?::(\\d{2}))?").find(normCmd)
            var hr = am1?.groupValues?.get(1)?.toIntOrNull() ?: -1
            val mn = am1?.groupValues?.get(2)?.toIntOrNull() ?: 0
            if (hr in 0..23 && mn in 0..59) {
                if ((normCmd.contains("sham") || normCmd.contains("raat") || normCmd.contains("pm")) && hr in 1..11) hr += 12
                val ai = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(android.provider.AlarmClock.EXTRA_HOUR, hr)
                    putExtra(android.provider.AlarmClock.EXTRA_MINUTES, mn)
                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, "IGRIS Alarm")
                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, false)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(ai)
                    val lbl = "%02d:%02d".format(hr, mn)
                    statusTv.text = "Alarm set: $lbl"
                    try { speakOrb("$lbl ka alarm laga diya") } catch (_: Exception) {}
                    try { logVoiceToBug("ORB_ALARM", lbl) } catch (_: Exception) {}
                } catch (_: Exception) {
                    statusTv.text = "Clock app nahi mila"
                }
                handler.postDelayed({ finish() }, 900L)
                return
            }
        }
        if (normCmd.contains("wifi") || normCmd.contains("wi-fi") || normCmd.contains("वायफाय") || normCmd.contains("वाईफाई")) {
            try {
                val wi = if (android.os.Build.VERSION.SDK_INT >= 29) Intent(android.provider.Settings.Panel.ACTION_WIFI)
                         else Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                startActivity(wi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                statusTv.text = "Wi-Fi panel opened"
                try { speakOrb("Wi-Fi khol diya") } catch (_: Exception) {}
            } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 600L)
            return
        }
        if (normCmd.contains("bluetooth") || normCmd.contains("ब्लूटूथ")) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                statusTv.text = "Bluetooth opened"
                try { speakOrb("Bluetooth settings khol di") } catch (_: Exception) {}
            } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 600L)
            return
        }

        // 00a. Daily Controls: Time, Date, Volume, Mute (Hindi + Marathi + English)
        if (normCmd.contains("time") || normCmd.contains("kitne baje") || normCmd.contains("kiti vajle") || normCmd.contains("समय") || normCmd.contains("किती वाजले")) {
            val tStr = java.text.SimpleDateFormat("h:mm a", Locale.US).format(java.util.Date())
            statusTv.text = "Time: $tStr"
            try { speakOrb("Abhi $tStr ho rahe hain") } catch (_: Exception) {}
            try { logVoiceToBug("ORB_TIME", tStr) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2000L)
            return
        }
        if (normCmd.contains("date") || normCmd.contains("tarikh") || normCmd.contains("tareekh") || normCmd.contains("kaun sa din") || normCmd.contains("तारीख") || normCmd.contains("दिनांक")) {
            val dStr = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.US).format(java.util.Date())
            statusTv.text = dStr
            try { speakOrb("Aaj $dStr hai") } catch (_: Exception) {}
            try { logVoiceToBug("ORB_DATE", dStr) } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 2200L)
            return
        }
        val am = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        if (normCmd.contains("volume badha") || normCmd.contains("volume up") || normCmd.contains("awaz tej") || normCmd.contains("awaz badha") || normCmd.contains("sound badha") || normCmd.contains("आवाज वाढव") || normCmd.contains("आवाज तेज")) {
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, 0)
            statusTv.text = "Volume UP"
            try { speakOrb("Volume badha diya") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 1000L)
            return
        }
        if (normCmd.contains("volume kam") || normCmd.contains("volume down") || normCmd.contains("awaz kam") || normCmd.contains("awaz dheemi") || normCmd.contains("sound kam") || normCmd.contains("आवाज कमी")) {
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, 0)
            statusTv.text = "Volume DOWN"
            try { speakOrb("Volume kam kar diya") } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 1000L)
            return
        }
        if (normCmd.contains("mute") || normCmd.contains("silent") || normCmd.contains("chup") || normCmd.contains("म्यूट") || normCmd.contains("सायलेंट")) {
            am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, android.media.AudioManager.FLAG_SHOW_UI)
            statusTv.text = "Muted"
            handler.postDelayed({ finish() }, 900L)
            return
        }


        // 00. Instant Hindi/Marathi/English Quick Actions (Torch, Camera, Battery)
        if (normCmd.contains("torch on") || normCmd.contains("torch chalu") || (normCmd.contains("torch") && normCmd.contains("on"))) {
            try {
                val cm = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                cm.cameraIdList.firstOrNull()?.let { cm.setTorchMode(it, true) }
                statusTv.text = "Torch ON!"
                speakOrb("Torch on kar diya boss")
            } catch (e: Exception) {
                statusTv.text = "Torch error: ${e.message}"
            }
            handler.postDelayed({ finish() }, 900L)
            return
        }
        if (normCmd.contains("torch off") || normCmd.contains("torch band") || (normCmd.contains("torch") && normCmd.contains("off"))) {
            try {
                val cm = getSystemService(android.content.Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                cm.cameraIdList.firstOrNull()?.let { cm.setTorchMode(it, false) }
                statusTv.text = "Torch OFF!"
                speakOrb("Torch band kar diya")
            } catch (e: Exception) {
                statusTv.text = "Torch error: ${e.message}"
            }
            handler.postDelayed({ finish() }, 900L)
            return
        }
        if (normCmd.contains("camera open") || normCmd.contains("open camera")) {
            try {
                startActivity(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                statusTv.text = "Camera khol diya!"
                speakOrb("Camera khol raha hoon")
            } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 600L)
            return
        }
        if (normCmd.contains("battery") || normCmd.contains("charge kitna") || normCmd.contains("बॅटरी") || normCmd.contains("बैटरी")) {
            try {
                val bm = getSystemService(android.content.Context.BATTERY_SERVICE) as android.os.BatteryManager
                val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                statusTv.text = "Battery: $pct%"
                speakOrb("Battery $pct percent hai")
                try {
                    val sp = getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    val prev = sp.getString("log", "") ?: ""
                    val lines = (prev.split("\n").filter { it.isNotBlank() } + "ORB_BAT | $pct%").takeLast(40)
                    sp.edit().putString("log", lines.joinToString("\n")).apply()
                } catch (_: Exception) {}
            } catch (_: Exception) {}
            handler.postDelayed({ finish() }, 1800L)
            return
        }

        // 0a. Smart Voice Call (Hindi + Marathi + English + Fuzzy Match)
        val lowCall = normCmd
        val isCallCmd = !lowCall.contains("youtube") && !lowCall.contains("video") && !lowCall.contains("whatsapp") && (
            Regex("\\b(call|dial)\\b").containsMatchIn(lowCall) ||
            lowCall.contains("phone lagao") || lowCall.contains("phone karo") || lowCall.contains("phone mila") ||
            lowCall.contains("phone lav") || lowCall.contains("phone lava") || lowCall.contains("call kara") ||
            lowCall.contains("कॉल") || lowCall.contains("फोन लगाओ") || lowCall.contains("फोन करो") ||
            lowCall.contains("फोन मिला") || lowCall.contains("फोन लाव") || lowCall.contains("फोन लावा") ||
            lowCall.contains("कॉल करा") || lowCall.contains("कॉल लाव") || lowCall.contains("कॉल लावा")
        )
        if (isCallCmd) {
            val digits = cmd.replace(Regex("[^0-9+]"), "")
            var targetNum: String? = if (digits.count { it.isDigit() } >= 7) digits else null
            var targetLabel = targetNum ?: ""
            val nameQuery = (" " + lowCall + " ")
                .replace(Regex("\\b(call|dial|phone|lagao|laga|karo|kar|kara|lav|lava|do|de|mila|milao|ko|la|na|please|pls|bhai|yaar|now|abhi|ek|zara|jara|to|the|my|me|ki|ka|ke)\\b"), " ")
                .replace(Regex("(?<=\\s)(कॉल|फोन|लगाओ|लगा|करो|कर|करा|लाव|लावा|दो|दे|मिलाओ|मिला|को|ला|ना|जरा|ज़रा|अभी|एक|कृपया)(?=\\s)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (targetNum == null && nameQuery.length >= 2) {
                val hasContacts = androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.READ_CONTACTS
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (!hasContacts) {
                    statusTv.text = "Contacts permission Allow karo!"
                    try {
                        val sp = getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                        val prev = sp.getString("log", "") ?: ""
                        val lines = (prev.split("\n").filter { it.isNotBlank() } + "ORB_CALL_PERM_DENIED | $cmd").takeLast(40)
                        sp.edit().putString("log", lines.joinToString("\n")).apply()
                    } catch (_: Exception) {}
                    handler.postDelayed({ finish() }, 1600L)
                    return
                }
                val mappedNick = nickPrefs.getString(nameQuery, null)
                val resolvedName = if (!mappedNick.isNullOrBlank()) mappedNick else nameQuery
                val aliases = contactAliases(resolvedName)
                val aliasPhons = aliases.map { phoneticNorm(it) }.filter { it.length >= 2 }.toSet()
                try {
                    val proj = arrayOf(
                        android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                        android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                    )
                    val cur = contentResolver.query(
                        android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        proj, null, null, null
                    )
                    cur?.use { c ->
                        var bestScore = 0
                        while (c.moveToNext()) {
                            val dn = (c.getString(0) ?: "").trim()
                            val num = (c.getString(1) ?: "").replace(Regex("[^0-9+]"), "")
                            if (dn.isEmpty() || num.length < 7) continue
                            val dl = dn.lowercase(Locale.ROOT)
                            val dp = phoneticNorm(dn)
                            val dWords = dl.split(Regex("\\s+")).filter { it.length >= 2 }
                            val dWordPhons = dWords.map { phoneticNorm(it) }.filter { it.length >= 2 }
                            var score = 0
                            for (a in aliases) {
                                if (a.length < 2) continue
                                if (dl == a) score = maxOf(score, 100)
                                else if (dWords.any { it == a }) score = maxOf(score, 92)
                                else if (dl.contains(a)) score = maxOf(score, 82)
                            }
                            if (score < 95) {
                                for (ap in aliasPhons) {
                                    if (dp == ap) score = maxOf(score, 95)
                                    else if (dWordPhons.any { it == ap }) score = maxOf(score, 88)
                                    else if (dp.contains(ap)) score = maxOf(score, 76)
                                    else {
                                        for (wp in dWordPhons) {
                                            val dist = editDist(wp, ap)
                                            val maxLen = maxOf(wp.length, ap.length)
                                            if (maxLen >= 4 && dist == 1) score = maxOf(score, 72)
                                            else if (maxLen >= 6 && dist <= 2) score = maxOf(score, 64)
                                        }
                                    }
                                }
                            }
                            if (score > bestScore) {
                                bestScore = score
                                targetNum = num
                                targetLabel = dn
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
            if (!targetNum.isNullOrBlank()) {
                val hasCallPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    this, android.Manifest.permission.CALL_PHONE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
                val callIntent = Intent(action, android.net.Uri.parse("tel:$targetNum")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    startActivity(callIntent)
                    statusTv.text = "Calling $targetLabel..."
                    speakOrb("$targetLabel ko call laga raha hoon")
                    val sp = getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    val prev = sp.getString("log", "") ?: ""
                    val tag = if (hasCallPerm) "ORB_CALL" else "ORB_DIAL"
                    val lines = (prev.split("\n").filter { it.isNotBlank() } + "$tag | $nameQuery -> $targetLabel ($targetNum)").takeLast(40)
                    sp.edit().putString("log", lines.joinToString("\n")).apply()
                } catch (e: Exception) {
                    statusTv.text = "Call failed: ${e.message}"
                }
                handler.postDelayed({ finish() }, 600L)
                return
            } else if (nameQuery.length >= 2) {
                statusTv.text = "Contact nahi mila: $nameQuery"
                speakOrb("$nameQuery contact nahi mila")
                try {
                    val sp = getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    val prev = sp.getString("log", "") ?: ""
                    val lines = (prev.split("\n").filter { it.isNotBlank() } + "ORB_CALL_MISS | $nameQuery").takeLast(40)
                    sp.edit().putString("log", lines.joinToString("\n")).apply()
                } catch (_: Exception) {}
                handler.postDelayed({ finish() }, 1600L)
                return
            }
        }

        // 0. Smart YouTube search ("YouTube par GamerFleet ki video", "YouTube search lofi", etc.)
        val low = normCmd
        if (low.contains("youtube") || low.contains("यूट्यूब") || low.contains("युटुब") || low.contains("ki video") || low.contains("video lagao") || low.contains("video dikhao") || low.contains("video chalao") || low.contains("video chalu") || low.contains("latest video") || low.contains("letest video") || low.contains("lest video") || low.contains("video latest") || low.contains("video letest") || low.contains("video lest") || low.contains("new video") || low.contains("nayi video") || low.contains("naya video") || low.contains("last video") || low.contains("song lagao") || low.contains("gaana") || low.contains("लेटेस्ट") || low.contains("नई वीडियो")) {
            val cleaned = (" " + low + " ")
                .replace(Regex("\\b(youtube|open|kholo|khol|chalu|chala|chalao|lagao|laga|do|de|dena|kar|search|karo|dikhao|play|on|per|par|pe|mein|me|usmein|usme|ismein|isme|ki|ka|ke|video|videos|song|songs|gaana|latest|letest|lest|last|new|naya|nayi|nai|recent|taza|taaza|wali|vali|the|a|in|for|please)\\b"), " ")
                .replace(Regex("(?<=\\s)(यूट्यूब|युटुब|पर|में|सर्च|करो|कर|लगाओ|लगा|दो|दे|दिखाओ|वीडियो|चलाओ|चला|खोलो|खोल|चालू|की|का|के|ओपन|लेटेस्ट|नई|नया|लास्ट|वाली)(?=\\s)"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (cleaned.length >= 2) {
                try {
                    val enc = java.net.URLEncoder.encode(cleaned, "UTF-8")
                    val isLatest = Regex("\\b(latest|letest|lest|last|new|naya|nayi|nai|recent|taza|taaza)\\b").containsMatchIn(low) || low.contains("लेटेस्ट") || low.contains("नई") || low.contains("नया") || low.contains("लास्ट")
                    val wantsSearchOnly = Regex("\\bsearch\\b").containsMatchIn(low) || low.contains("सर्च")
                    val wantsPlay = !wantsSearchOnly && (isLatest || Regex("\\b(play|chalu|chala|chalao|laga|lagao)\\b").containsMatchIn(low) || low.contains("लगाओ") || low.contains("लगा") || low.contains("चलाओ") || low.contains("चालू"))
                    val sortParam = if (isLatest) "&sp=CAI%3D" else ""
                    val searchUrl = "https://www.youtube.com/results?search_query=$enc$sortParam"
                    if (wantsPlay) {
                        val appCtx = applicationContext
                        val qLog = cleaned
                        Thread {
                            var videoId: String? = null
                            try {
                                val conn = (java.net.URL(searchUrl).openConnection() as java.net.HttpURLConnection).apply {
                                    connectTimeout = 4500
                                    readTimeout = 4500
                                    requestMethod = "GET"
                                    setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                                    setRequestProperty("Accept-Language", "en-US,en;q=0.9,hi;q=0.8")
                                }
                                if (conn.responseCode == 200) {
                                    val html = conn.inputStream.bufferedReader().use { it.readText() }
                                    val m1 = Regex("\"videoRenderer\":\\{\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)
                                    val m2 = Regex("\"videoId\":\"([a-zA-Z0-9_-]{11})\"").find(html)
                                    videoId = m1?.groupValues?.get(1) ?: m2?.groupValues?.get(1)
                                }
                                conn.disconnect()
                            } catch (_: Exception) {}
                            val playUrl = if (videoId != null) "https://www.youtube.com/watch?v=$videoId" else searchUrl
                            val ytUri = android.net.Uri.parse(playUrl)
                            val ytIntent = Intent(Intent.ACTION_VIEW, ytUri).apply {
                                setPackage("com.google.android.youtube")
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            try {
                                appCtx.startActivity(ytIntent)
                            } catch (_: Exception) {
                                try {
                                    appCtx.startActivity(Intent(Intent.ACTION_VIEW, ytUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                                } catch (_: Exception) {}
                            }
                            try {
                                val tag = if (videoId != null) "ORB_YT_PLAY:$videoId" else "ORB_YT_FALLBACK"
                                val sp = appCtx.getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                                val prev = sp.getString("log", "") ?: ""
                                val lines = (prev.split("\n").filter { it.isNotBlank() } + "$tag | $qLog").takeLast(40)
                                sp.edit().putString("log", lines.joinToString("\n")).apply()
                            } catch (_: Exception) {}
                        }.start()
                    } else {
                        val ytUri = android.net.Uri.parse(searchUrl)
                        val ytIntent = Intent(Intent.ACTION_VIEW, ytUri).apply {
                            setPackage("com.google.android.youtube")
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        try {
                            startActivity(ytIntent)
                        } catch (_: Exception) {
                            startActivity(Intent(Intent.ACTION_VIEW, ytUri).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                        }
                    }
                    val msg = if (wantsPlay) "YouTube par play: $cleaned" else "YouTube par search: $cleaned"
                    logVoiceToBug("ORB_YT", "Heard=\"$cmd\" -> $msg")
                    statusTv.text = msg
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    handler.postDelayed({ finish() }, 450L)
                    return
                } catch (_: Exception) {}
            }
        }

        // 1. Try instant native reflex right inside Golden Orb (YouTube, Instagram, WhatsApp, etc.)
        val reflex = try { IgrisReflexRouter.tryHandle(this, cmd) } catch (_: Exception) { null }
        if (!reflex.isNullOrBlank()) {
            logVoiceToBug("ORB_REFLEX", "Heard=\"$cmd\" -> $reflex")
            statusTv.text = reflex
            Toast.makeText(this, reflex, Toast.LENGTH_SHORT).show()
            handler.postDelayed({ finish() }, 450L)
            return
        }

        // 1b. AI JSON Intent Router (handles any natural Hindi/Marathi/Hinglish sentence!)
        if (!aiRoutedOnce) {
            val gk = try {
                getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, android.content.Context.MODE_PRIVATE)
                    .getString(IgrisReplyOverlayService.KEY_GROQ, "")?.trim().orEmpty()
            } catch (_: Exception) { "" }
            if (gk.startsWith("gsk_") && gk.length >= 25) {
                aiRouteWithGroq(cmd, gk)
                return
            }
        }
        // 2. Otherwise forward command directly to MainActivity (no lost speech!)
        forwardToMain(cmd)
    }

    private fun openMainAndFinish(forwardCmd: String?) {
        if (handled) return
        if (isDeviceLocked()) {
            closeOrbSmoothly()
            return
        }
        handled = true
        stopRecognizer()
        stopAllOrbAudio()
        handler.removeCallbacksAndMessages(null)
        try {
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_wake_word", true)
                putExtra("wake_text", forwardCmd ?: wakeText)
            }
            startActivity(launch)
        } catch (_: Exception) {}
        finish()
    }


    private fun logVoiceToBug(tag: String, msg: String) {
        try {
            val prefs = getSharedPreferences("igris_voice_log", MODE_PRIVATE)
            val old = prefs.getString("entries", "").orEmpty()
            val ts = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
            val line = "[$ts] [$tag] $msg"
            val list = (old.lines().filter { it.isNotBlank() } + line).takeLast(40)
            prefs.edit().putString("entries", list.joinToString("\n")).apply()
        } catch (_: Exception) {}
    }

    private fun stopRecognizer() {
        whisperCancelled = true
        try { speechRec?.cancel() } catch (_: Exception) {}
        try { speechRec?.destroy() } catch (_: Exception) {}
        speechRec = null
    }

    override fun onPause() {
        stopRecognizer()
        stopAllOrbAudio()
        super.onPause()
    }

    override fun onDestroy() {
        stopRecognizer()
        stopAllOrbAudio()
        try { orbTts?.shutdown() } catch (_: Exception) {}
        orbTts = null
        try { IgrisWakeService.resumeAfterOrb() } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
