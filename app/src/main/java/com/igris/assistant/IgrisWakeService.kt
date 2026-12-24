package com.igris.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import org.vosk.android.StorageService
import java.io.IOException
import java.util.Locale
import kotlin.random.Random

class IgrisWakeService : Service(), TextToSpeech.OnInitListener, RecognitionListener {
    companion object {
        const val CHANNEL_ID = "igris_wake_channel"
        const val ACTION_STOP = "com.igris.assistant.STOP_WAKE"
        private val WAKE_REGEX = Regex("(?<![a-z])(arise|arice|arize|a rise|arrays|allies|igris|igrees|egres|egris|egress|a grease|igress|aigris|hi gris|he gris|i guess|iris|agree)(?![a-z])")
        private val WAKE_REPLIES = listOf(
            "Haan boss, sun raha hoon! Bolo kya karna hai?",
            "Active hoon bhai, hukm karo!",
            "Online hoon boss, poora focus tum par hai.",
            "Jee boss, IGRIS haazir hai!",
            "Arise mode ON! Batao kya kaam hai?",
            "Sun raha hoon boss, command do."
        )
    }

    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var isSpeaking = false
    private var awaitingCommandUntil = 0L
    private var lastTriggerMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Igris::WakeMicLock").apply {
            setReferenceCounted(false)
        }
        try {
            tts = TextToSpeech(this, this)
        } catch (_: Exception) {}
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            try {
                val res = tts?.setLanguage(Locale("hi", "IN"))
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts?.setLanguage(Locale("en", "IN"))
                }
                tts?.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                pickDeepMaleVoice(Locale("hi", "IN"))
                tts?.setPitch(0.80f)
                tts?.setSpeechRate(0.94f)
                ttsReady = true
            } catch (_: Exception) {
                ttsReady = true
            }
        }
    }

    private fun pickDeepMaleVoice(locale: Locale) {
        try {
            val voices = tts?.voices ?: return
            val femaleHints = listOf("hia", "cfn", "ahp", "cxx", "ena", "female", "woman", "sfg", "gba", "gbc")
            val malePrefs = listOf("hie", "hid", "gbb", "gbd", "ene", "end", "tpd", "iom", "iol", "male")
            val lang = locale.language.lowercase(Locale.ROOT)
            val candidates = voices.filter {
                it.locale.language.lowercase(Locale.ROOT) == lang &&
                femaleHints.none { f -> it.name.lowercase(Locale.ROOT).contains(f) }
            }
            val best = candidates.firstOrNull { v ->
                malePrefs.any { m -> v.name.lowercase(Locale.ROOT).contains(m) }
            } ?: candidates.firstOrNull()
            if (best != null) tts?.voice = best
        } catch (_: Exception) {}
    }

    private fun speakFromService(text: String) {
        if (text.isBlank()) return
        isSpeaking = true
        try {
            if (ttsReady && tts != null) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "igris_svc_tts")
            }
        } catch (_: Exception) {}
        handler.postDelayed({ isSpeaking = false }, 3200L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            running = false
            stopSelf()
            return START_NOT_STICKY
        }
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(901, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(901, notif)
        }
        try { wakeLock?.acquire(60 * 60 * 1000L) } catch (_: Exception) {}
        if (!running) {
            running = true
            initVoskModel()
        }
        return START_STICKY
    }

    private fun initVoskModel() {
        StorageService.unpack(
            this,
            "model",
            "model",
            { unpackedModel ->
                model = unpackedModel
                startVoskListening()
                handler.postDelayed({
                    updateNotif("Ready! Listening for arise / igris...")
                    speakFromService("IGRIS offline voice ready. Zero beep mode active.")
                }, 700L)
            },
            { exception ->
                android.util.Log.e("IGRIS_VOSK", "Model unpack failed: ${exception?.message}")
                updateNotif("ERROR: Model failed: ${exception?.message}")
                speakFromService("Offline voice model load nahi hua.")
                stopSelf()
            }
        )
    }

    private fun startVoskListening() {
        val m = model ?: return
        try {
            speechService?.stop()
            speechService?.shutdown()
            val rec = Recognizer(m, 16000.0f)
            speechService = SpeechService(rec, 16000.0f).apply {
                startListening(this@IgrisWakeService)
            }
        } catch (e: IOException) {
            android.util.Log.e("IGRIS_VOSK", "Start listening failed: ${e.message}")
        }
    }

    private fun handleHeardText(text: String, isFinal: Boolean) {
        if (!running || isSpeaking) return
        val spoken = text.lowercase(Locale.ROOT).trim()
        if (spoken.isEmpty()) return
        if (isFinal) updateNotif("Heard: $spoken")
        val now = System.currentTimeMillis()
        if (WAKE_REGEX.containsMatchIn(spoken)) {
            if (now - lastTriggerMs < 2500L) return
            val rest = spoken.replace(WAKE_REGEX, " ")
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            if (rest.isEmpty()) {
                lastTriggerMs = now
                awaitingCommandUntil = now + 15000L
                val reply = WAKE_REPLIES[Random.nextInt(WAKE_REPLIES.size)]
                speakFromService(reply)
            } else if (isFinal) {
                lastTriggerMs = now
                awaitingCommandUntil = 0L
                speakFromService("Samajh gaya boss, kar raha hoon.")
                wakeAndLaunchIgris(spoken)
            }
        } else if (isFinal && now < awaitingCommandUntil && now - lastTriggerMs > 1800L) {
            lastTriggerMs = now
            awaitingCommandUntil = 0L
            speakFromService("Theek hai boss, kar raha hoon.")
            wakeAndLaunchIgris("igris $spoken")
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        val t = try { JSONObject(hypothesis ?: "{}").optString("partial") } catch (_: Exception) { "" }
        handleHeardText(t, false)
    }

    override fun onResult(hypothesis: String?) {
        val t = try { JSONObject(hypothesis ?: "{}").optString("text") } catch (_: Exception) { "" }
        handleHeardText(t, true)
    }

    override fun onFinalResult(hypothesis: String?) {
        val t = try { JSONObject(hypothesis ?: "{}").optString("text") } catch (_: Exception) { "" }
        handleHeardText(t, true)
    }

    override fun onError(exception: Exception?) {
        android.util.Log.w("IGRIS_VOSK", "Vosk error: ${exception?.message}")
        if (running) handler.postDelayed({ startVoskListening() }, 1500L)
    }

    override fun onTimeout() {
        if (running) startVoskListening()
    }

    private fun wakeAndLaunchIgris(commandText: String) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val screenWl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Igris::ScreenWake"
            )
            screenWl.acquire(4000L)
            val launch = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("from_wake_word", true)
                putExtra("wake_text", commandText)
            }
            startActivity(launch)
        } catch (_: Exception) {}
    }


    private fun updateNotif(sub: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val stopIntent = Intent(this, IgrisWakeService::class.java).apply { action = ACTION_STOP }
            val stopPi = PendingIntent.getService(
                this, 0, stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val openPi = PendingIntent.getActivity(
                this, 1, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, CHANNEL_ID)
                    else { @Suppress("DEPRECATION") Notification.Builder(this) }
            val n = b.setContentTitle("IGRIS Offline Wake (Zero Beep)")
                .setContentText(sub.take(80))
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(openPi)
                .addAction(android.R.drawable.ic_media_pause, "STOP", stopPi)
                .build()
            nm?.notify(901, n)
        } catch (_: Exception) {}
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "Igris Wake Word", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, IgrisWakeService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("IGRIS Offline Wake (Zero Beep)")
            .setContentText("Listening for \"arise\" / \"igris\" · Tap STOP to pause")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopPi)
            .build()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        try { speechService?.stop(); speechService?.shutdown() } catch (_: Exception) {}
        try { model?.close() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
