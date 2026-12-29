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
        @Volatile var orbActive: Boolean = false
        @Volatile private var activeInstance: IgrisWakeService? = null
        fun pauseForOrb() {
            orbActive = true
            activeInstance?.let { s ->
                s.handoffUntil = System.currentTimeMillis() + 18000L
                try { s.speechService?.stop() } catch (_: Exception) {}
                try { s.speechService?.shutdown() } catch (_: Exception) {}
                s.speechService = null
            }
        }
        fun resumeAfterOrb() {
            orbActive = false
            activeInstance?.handoffUntil = 0L
            try { activeInstance?.let { s -> if (s.running) s.handler.postDelayed({ if (!orbActive && s.running) s.startVoskListening() }, 700L) } } catch (_: Exception) {}
        }
        const val CHANNEL_ID = "igris_wake_channel"
        const val ACTION_STOP = "com.igris.assistant.STOP_WAKE"
        private const val VOSK_GRAMMAR = """["arise","a rise","igris","iris","[unk]"]"""
        private val WAKE_REGEX = Regex("(?<![a-z])(arise|arice|arize|a rise|arrays|allies|igris|igrees|egres|egris|egress|a grease|igress|aigris|hi gris|he gris|i guess|iris|agree)(?![a-z])")
        private val WAKE_REPLIES = listOf(
            "Jee boss?",
            "Haan boss?",
            "Bolo?",
            "Online boss."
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
    private var handoffUntil = 0L
    private var lastTriggerMs = 0L
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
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
        try { speechService?.setPause(true) } catch (_: Exception) {}
        try {
            if (ttsReady && tts != null) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "igris_svc_tts")
            }
        } catch (_: Exception) {}
        val waitMs = (text.length * 95L).coerceIn(3200L, 6500L) + 800L
        handler.postDelayed({
            isSpeaking = false
            if (System.currentTimeMillis() >= handoffUntil && !orbActive) { try { speechService?.setPause(false) } catch (_: Exception) {} }
        }, waitMs)
    }

    private fun safeEnterForeground(notif: Notification, withMicType: Boolean): Boolean {
        return try {
            if (withMicType && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(901, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(901, notif)
            }
            true
        } catch (_: Exception) {
            try {
                startForeground(901, notif)
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private fun safeStopForegroundAndSelf() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) {}
        try { stopSelf() } catch (_: Exception) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification()
        val hasMic = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
            checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

        if (intent?.action == ACTION_STOP) {
            running = false
            // Android 12+: satisfy foreground contract before stopSelf() when started via startForegroundService()
            safeEnterForeground(notif, withMicType = false)
            safeStopForegroundAndSelf()
            return START_NOT_STICKY
        }

        if (!hasMic) {
            running = false
            safeEnterForeground(notif, withMicType = false)
            safeStopForegroundAndSelf()
            return START_NOT_STICKY
        }

        if (!safeEnterForeground(notif, withMicType = true)) {
            running = false
            safeStopForegroundAndSelf()
            return START_NOT_STICKY
        }

        try { wakeLock?.acquire() } catch (_: Exception) {}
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
        if (orbActive) return
        val m = model ?: return
        try {
            speechService?.stop()
            speechService?.shutdown()
            val rec = try { Recognizer(m, 16000.0f, VOSK_GRAMMAR) } catch (_: Exception) { Recognizer(m, 16000.0f) }
            speechService = SpeechService(rec, 16000.0f).apply {
                startListening(this@IgrisWakeService)
            }
        } catch (e: IOException) {
            android.util.Log.e("IGRIS_VOSK", "Start listening failed: ${e.message}")
        }
    }


    private fun tryExecuteOfflineAction(spoken: String): String? {
        val s = spoken.lowercase(Locale.ROOT).trim()
        if (Regex("\\b(torch|flash|flashlight|light)\\b").containsMatchIn(s)) {
            val turnOff = Regex("\\b(off|band|close|stop)\\b").containsMatchIn(s)
            return try {
                val cm = getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
                val id = cm.cameraIdList.firstOrNull {
                    cm.getCameraCharacteristics(it).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                }
                if (id != null) {
                    cm.setTorchMode(id, !turnOff)
                    if (turnOff) "Torch band kar di boss." else "Torch chalu kar di boss."
                } else null
            } catch (_: Exception) { null }
        }
        if (Regex("\\b(battery|charge|charging)\\b").containsMatchIn(s)) {
            return try {
                val bm = getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                val pct = bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
                "Battery abhi $pct percent hai boss."
            } catch (_: Exception) { null }
        }
        if (Regex("\\b(time|samay|clock|baje)\\b").containsMatchIn(s)) {
            val sdf = java.text.SimpleDateFormat("h:mm a", Locale("en", "IN"))
            return "Abhi ${sdf.format(java.util.Date())} ho rahe hain boss."
        }
        if (Regex("\\b(date|day|tarikh|today)\\b").containsMatchIn(s)) {
            val sdf = java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale("en", "IN"))
            return "Aaj ${sdf.format(java.util.Date())} hai boss."
        }
        if (Regex("\\b(volume|sound|awaaz|mute)\\b").containsMatchIn(s)) {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                when {
                    Regex("\\b(mute|silent|chup)\\b").containsMatchIn(s) -> {
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_MUTE, 0)
                        "Media mute kar diya boss."
                    }
                    Regex("\\b(up|high|full|badhao|increase|louder|loud)\\b").containsMatchIn(s) -> {
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_RAISE, 0)
                        "Volume badha diya boss."
                    }
                    Regex("\\b(down|low|kam|decrease|quieter)\\b").containsMatchIn(s) -> {
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
                        am.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, android.media.AudioManager.ADJUST_LOWER, 0)
                        "Volume kam kar diya boss."
                    }
                    else -> null
                }
            } catch (_: Exception) { null }
        }
        val apps = mapOf(
            "whatsapp" to "com.whatsapp",
            "youtube" to "com.google.android.youtube",
            "instagram" to "com.instagram.android",
            "chrome" to "com.android.chrome",
            "gmail" to "com.google.android.gm",
            "maps" to "com.google.android.apps.maps",
            "camera" to "com.android.camera2"
        )
        if (Regex("\\b(open|start|launch|kholo|chalu)\\b").containsMatchIn(s)) {
            for ((name, pkg) in apps) {
                if (s.contains(name)) {
                    return try {
                        val li = packageManager.getLaunchIntentForPackage(pkg)
                        if (li != null) {
                            li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            startActivity(li)
                            "$name khol raha hoon boss."
                        } else null
                    } catch (_: Exception) { null }
                }
            }
            if (s.contains("setting")) {
                return try {
                    startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    "Settings khol di boss."
                } catch (_: Exception) { null }
            }
        }
        return null
    }

    private fun handleHeardText(text: String, isFinal: Boolean) {
        if (!running || isSpeaking) return
        val spoken = text.lowercase(Locale.ROOT).replace("[unk]", "").trim()
        if (spoken.isEmpty()) return
        if (isFinal) updateNotif("Heard: $spoken")
        val now = System.currentTimeMillis()
        if (WAKE_REGEX.containsMatchIn(spoken)) {
            if (now - lastTriggerMs < 8000L) return
            val rest = spoken.replace(WAKE_REGEX, " ")
                .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            if (isFinal && rest.isEmpty()) {
                lastTriggerMs = now
                awaitingCommandUntil = 0L
                updateNotif("Wake heard! Listening for command...")
                val reply = WAKE_REPLIES[Random.nextInt(WAKE_REPLIES.size)]
                speakFromService(reply)
                try { speechService?.stop() } catch (_: Exception) {}
                handoffUntil = System.currentTimeMillis() + 14000L
                handler.postDelayed({ wakeAndLaunchIgris("igris") }, 900L)
                handler.postDelayed({ try { speechService?.startListening(this@IgrisWakeService) } catch (_: Exception) {} }, 14000L)
            } else if (isFinal) {
                lastTriggerMs = now
                awaitingCommandUntil = 0L
                val direct = tryExecuteOfflineAction(rest)
                if (direct != null) { speakFromService(direct) } else { speakFromService("Samajh gaya boss, kar raha hoon."); wakeAndLaunchIgris(spoken) }
            }
        } else if (isFinal && spoken.length >= 4 && now < awaitingCommandUntil && now - lastTriggerMs > 2200L) {
            lastTriggerMs = now
            awaitingCommandUntil = 0L
            val direct = tryExecuteOfflineAction(spoken)
            if (direct != null) { updateNotif("Done: $spoken"); speakFromService(direct) } else { updateNotif("Sent: $spoken"); wakeAndLaunchIgris("igris $spoken") }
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
        if (running) handler.postDelayed({ if (running) startVoskListening() }, 1500L)
    }

    private fun wakeAndLaunchIgris(commandText: String) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            val screenWl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "Igris::ScreenWake"
            )
            screenWl.acquire(4500L)

            val launch = Intent(this, WakeOrbActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION
                )
                putExtra("from_wake_word", true)
                putExtra("wake_text", commandText)
            }

            // High-priority full-screen intent notification (required for Android 14/15 lock screen)
            val fsiChannel = "igris_orb_fsi_channel"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val ch = android.app.NotificationChannel(
                    fsiChannel,
                    "Igris Wake Orb",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Shows golden orb over lock screen on Arise/Igris"
                    lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                    setSound(null, null)
                }
                nm.createNotificationChannel(ch)
            }

            val piFlags = android.app.PendingIntent.FLAG_UPDATE_CURRENT or
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M)
                    android.app.PendingIntent.FLAG_IMMUTABLE else 0
            val pi = android.app.PendingIntent.getActivity(this, 7077, launch, piFlags)

            val notif = androidx.core.app.NotificationCompat.Builder(this, fsiChannel)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("IGRIS · ARISE")
                .setContentText("Listening...")
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                .setCategory(androidx.core.app.NotificationCompat.CATEGORY_CALL)
                .setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setTimeoutAfter(6000L)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .build()

            nm.notify(7077, notif)
            try { startActivity(launch) } catch (_: Exception) {}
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
                .setOngoing(true)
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
            .setOngoing(true)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_media_pause, "STOP", stopPi)
            .build()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        orbActive = false
        running = false
        handler.removeCallbacksAndMessages(null)
        try { speechService?.stop(); speechService?.shutdown() } catch (_: Exception) {}
        try { model?.close() } catch (_: Exception) {}
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
