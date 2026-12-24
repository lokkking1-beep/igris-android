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
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.random.Random

class IgrisWakeService : Service(), TextToSpeech.OnInitListener {
    companion object {
        const val CHANNEL_ID = "igris_wake_channel"
        const val ACTION_STOP = "com.igris.assistant.STOP_WAKE"
        private val WAKE_REGEX = Regex("(?<![a-z])(arise|arice|arize|a rise|igris|igrees|egres|egris|igress|aigris|hi gris)(?![a-z])")
        private val WAKE_REPLIES = listOf(
            "Haan boss, sun raha hoon! Bolo kya karna hai?",
            "Active hoon bhai, hukm karo!",
            "Online hoon boss, poora focus tum par hai.",
            "Jee boss, IGRIS haazir hai!",
            "Arise mode ON! Batao kya kaam hai?",
            "Sun raha hoon boss, command do."
        )
    }

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val handler = Handler(Looper.getMainLooper())
    private var running = false
    private var isSpeaking = false
    private var awaitingCommandUntil = 0L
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
        handler.postDelayed({ isSpeaking = false }, 3500L)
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
            handler.postDelayed({
                speakFromService("IGRIS wake word active. Arise ya Igris bolo.")
            }, 900L)
            handler.postDelayed({ startListenOnce() }, 3500L)
        }
        return START_STICKY
    }


    private fun muteBeepStreams(mute: Boolean) {
        try {
            if (mute && isSpeaking) return
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val flag = if (mute) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, flag, 0)
                am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, flag, 0)
                am.adjustStreamVolume(AudioManager.STREAM_MUSIC, flag, 0)
            }
        } catch (_: Exception) {}
    }

    private fun startListenOnce() {
        handler.post {
            if (!running) return@post
            if (isSpeaking) {
                handler.postDelayed({ startListenOnce() }, 1200L)
                return@post
            }
            try { recognizer?.destroy() } catch (_: Exception) {}
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                stopSelf()
                return@post
            }
            recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) { handler.postDelayed({ muteBeepStreams(false) }, 120L) }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        muteBeepStreams(false)
                        if (running) handler.postDelayed({ startListenOnce() }, 2800L)
                    }
                    override fun onResults(results: Bundle?) {
                        muteBeepStreams(false)
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                        val now = System.currentTimeMillis()
                        val hit = matches.firstOrNull { WAKE_REGEX.containsMatchIn(it.lowercase(Locale.ROOT)) }
                        var delayMs = 2800L
                        if (hit != null) {
                            val spoken = hit.lowercase(Locale.ROOT).trim()
                            val rest = spoken.replace(WAKE_REGEX, " ")
                                .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
                            if (rest.isEmpty()) {
                                awaitingCommandUntil = now + 15000L
                                val reply = WAKE_REPLIES[Random.nextInt(WAKE_REPLIES.size)]
                                speakFromService(reply)
                                delayMs = 3600L
                            } else {
                                awaitingCommandUntil = 0L
                                speakFromService("Samajh gaya boss, kar raha hoon.")
                                wakeAndLaunchIgris(spoken)
                                delayMs = 5500L
                            }
                        } else if (now < awaitingCommandUntil && matches.isNotEmpty()) {
                            val cmd = matches.first().lowercase(Locale.ROOT).trim()
                            if (cmd.isNotBlank()) {
                                awaitingCommandUntil = 0L
                                speakFromService("Theek hai boss, kar raha hoon.")
                                wakeAndLaunchIgris("igris $cmd")
                                delayMs = 5500L
                            }
                        }
                        if (running) handler.postDelayed({ startListenOnce() }, delayMs)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 900L)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            }
            try {
                muteBeepStreams(true)
                recognizer?.startListening(recIntent)
                handler.postDelayed({ muteBeepStreams(false) }, 450L)
            } catch (_: Exception) {
                if (running) handler.postDelayed({ startListenOnce() }, 1600L)
            }
        }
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
            .setContentTitle("IGRIS listening for \"arise\" / \"igris\"")
            .setContentText("Hands-free voice active · Tap STOP to save battery")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopPi)
            .build()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        try { recognizer?.destroy() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        muteBeepStreams(false)
        super.onDestroy()
    }
}
