package com.igris.assistant
import android.content.IntentFilter
import android.content.BroadcastReceiver

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.widget.Toast
import java.io.File
import android.os.Build
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.telecom.TelecomManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.util.Locale

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {
    private var pageReady = false
    private var pendingWakeText: String? = null
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> sendJs("window.onScreenState && window.onScreenState(false);")
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> sendJs("window.onScreenState && window.onScreenState(true);")
            }
        }
    }


    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var lockedEnVoice: android.speech.tts.Voice? = null
    private var lockedHiVoice: android.speech.tts.Voice? = null
    private var speechRecognizer: SpeechRecognizer? = null
    private var wakeLoopActive = false
    private var wakeLang = "en-IN"
    private val wakeHandler = Handler(Looper.getMainLooper())
    private var wakeRestartRunnable: Runnable? = null
    private val sfxPlayers = mutableListOf<MediaPlayer>()
    private var introPlayer: MediaPlayer? = null
    private var edgeTtsPlayer: MediaPlayer? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try { IgrisWeatherReceiver.scheduleFromPrefs(this) } catch (_: Exception) {}
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            try {
                if (IgrisAccessibilityService.instance == null && !isFinishing) {
                    android.app.AlertDialog.Builder(this)
                        .setTitle("Enable Igris Accessibility")
                        .setMessage("YouTube Auto Skip Ad aur Phase 1/2 smart actions ke liye Accessibility ON karo.")
                        .setPositiveButton("Enable Now") { _, _ ->
                            try {
                                startActivity(android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            } catch (_: Exception) {}
                        }
                        .setNegativeButton("Later", null)
                        .show()
                }
            } catch (_: Exception) {}
        }, 1800L)
        // Keep MainActivity off the lock screen; only WakeOrbActivity shows when locked.
        requestIgrisPermissions()
        tts = try {
            TextToSpeech(this, this, "com.google.android.tts")
        } catch (_: Exception) {
            TextToSpeech(this, this)
        }
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            setBackgroundColor(Color.parseColor("#03060E"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: android.webkit.ConsoleMessage): Boolean {
                    if (cm.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                        android.util.Log.e("IGRIS_JS", "${cm.message()} @${cm.lineNumber()}")
                    }
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                this@MainActivity.pageReady = true
                this@MainActivity.deliverWakeText()
            }
        }
            addJavascriptInterface(IgrisBridge(this@MainActivity), "IgrisNative")
            addJavascriptInterface(CoreBridge(this@MainActivity), "IgrisCore")
            loadUrl(IgrisUpdater.getStartUrl(this@MainActivity))
        }
        volumeControlStream = AudioManager.STREAM_MUSIC
        window.statusBarColor = Color.parseColor("#03060E")
        window.navigationBarColor = Color.parseColor("#03060E")
        setContentView(webView)
        try {
            val sf = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, sf, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, sf)
            }
        } catch (_: Exception) {}
        handleWakeIntent(intent)

    }

    private fun isKnownFemaleVoice(name: String): Boolean =
        IgrisTtsHelper.isFemaleVoice(name)

    private fun isKnownMaleVoice(name: String): Boolean =
        IgrisTtsHelper.isMaleVoice(name)

    private fun findBestStableVoice(engine: TextToSpeech, target: Locale): android.speech.tts.Voice? =
        IgrisTtsHelper.selectBestMaleVoice(engine, target)

    private fun pickBestHumanVoice(engine: TextToSpeech, target: Locale) {
        val isHi = target.language.lowercase(Locale.ROOT) == "hi"
        val cached = if (isHi) lockedHiVoice else lockedEnVoice
        if (cached != null && !IgrisTtsHelper.isFemaleVoice(cached.name)) {
            try { engine.voice = cached; return } catch (_: Exception) {}
        }
        val best = findBestStableVoice(engine, target)
        if (best != null) {
            if (isHi) lockedHiVoice = best else lockedEnVoice = best
            try { engine.voice = best } catch (_: Exception) { engine.language = target }
        } else {
            engine.language = target
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            lockedEnVoice = findBestStableVoice(tts!!, Locale("en", "IN"))
            lockedHiVoice = findBestStableVoice(tts!!, Locale("hi", "IN"))
            val picked = lockedHiVoice ?: lockedEnVoice
            if (picked != null) tts?.voice = picked
            tts?.setPitch(IgrisTtsHelper.DEEP_MALE_PITCH)
            tts?.setSpeechRate(IgrisTtsHelper.NATURAL_RATE)
        }
    }

    private val hinglishWords = setOf(
        "bhai", "yaar", "dost", "haan", "ha", "nahi", "na", "hai", "hain", "hoon", "tha", "thi", "the",
        "ho", "gaya", "gayi", "gaye", "diya", "diye", "liya", "kar", "karo", "kardo", "karna", "karke",
        "kya", "kaise", "kaisa", "kaisi", "kab", "kahan", "kaun", "kyun", "kitna", "kitni", "kitne",
        "bata", "batao", "bhej", "bhejo", "khol", "kholo", "chalu", "band", "jalao", "bajao", "chalao",
        "lagao", "suno", "sun", "bolo", "bol", "dekh", "dekho", "rakh", "rakho", "seekh", "sikh",
        "yaad", "yad", "abhi", "aaj", "kal", "subah", "shaam", "raat", "dopahar", "baje", "samay",
        "mera", "meri", "mere", "tera", "teri", "tere", "tumhara", "tumhari", "aapka", "aapki",
        "main", "mein", "me", "se", "ko", "ke", "ka", "ki", "pe", "par", "aur", "phir", "toh", "bhi",
        "sab", "kuch", "bahut", "thoda", "zyada", "jyada", "kam", "accha", "achha", "theek", "thik",
        "mast", "sahi", "badhiya", "bhook", "khana", "chai", "paani", "neend", "tension", "masti",
        "mazak", "joke", "dimag", "dil", "raha", "rahi", "rahe", "hoga", "hogi", "honge", "sakta",
        "chahiye", "milega", "milta", "mila", "naam", "kaam", "baat", "scene", "tareeka", "zindagi"
    )

    private val hindiTtsMap = listOf(
        "torch on kar diya" to "टॉर्च चालू कर दिया",
        "torch off kar diya" to "टॉर्च बंद कर दिया",
        "volume 100% full kar diya" to "वॉल्यूम पूरा सौ प्रतिशत कर दिया",
        "volume 20% kam kar diya" to "वॉल्यूम कम कर दिया",
        "volume mute (0%) kar diya" to "वॉल्यूम म्यूट कर दिया",
        "home screen par aa gaye" to "होम स्क्रीन पर आ गए",
        "back kar diya" to "बैक कर दिया",
        "khol diya" to "खोल दिया",
        "set kar diya" to "सेट कर दिया",
        "start kar diya" to "शुरू कर दिया",
        "kar diya" to "कर दिया",
        "kar raha hoon" to "कर रहा हूँ",
        "sun raha hoon" to "सुन रहा हूँ",
        "batao" to "बताओ",
        "bata" to "बता",
        "bhai" to "भाई",
        "yaar" to "यार",
        "dost" to "दोस्त",
        "haan" to "हाँ",
        "nahi" to "नहीं",
        "hai" to "है",
        "hain" to "हैं",
        "hoon" to "हूँ",
        "gaya" to "गया",
        "diya" to "दिया",
        "kya" to "क्या",
        "abhi" to "अभी",
        "aaj" to "आज",
        "subah" to "सुबह",
        "shaam" to "शाम",
        "raat" to "रात",
        "baje" to "बजे",
        "baj rahe hain" to "बज रहे हैं",
        "ho rahe hain" to "हो रहे हैं",
        "mera" to "मेरा",
        "tera" to "तेरा",
        "tere" to "तेरे",
        "main" to "मैं",
        "mein" to "में",
        "bahut" to "बहुत",
        "thoda" to "थोड़ा",
        "accha" to "अच्छा",
        "achha" to "अच्छा",
        "theek" to "ठीक",
        "thik" to "ठीक",
        "mast" to "मस्त",
        "sahi" to "सही",
        "badhiya" to "बढ़िया",
        "yaad" to "याद",
        "yad" to "याद",
        "seekh liya" to "सीख लिया",
        "chahiye" to "चाहिए",
        "khana" to "खाना",
        "paani" to "पानी",
        "chai" to "चाय",
        "masti" to "मस्ती",
        "naam" to "नाम",
        "kaam" to "काम",
        "baat" to "बात",
        "aur" to "और",
        "phir" to "फिर",
        "bhi" to "भी",
        "sab" to "सब",
        "kuch" to "कुछ",
        "kitni" to "कितनी",
        "kitna" to "कितना",
        "kitne" to "कितने",
        "battery" to "बैटरी",
        "alarm" to "अलार्म",
        "timer" to "टाइमर",
        "volume" to "वॉल्यूम",
        "torch" to "टॉर्च",
        "phone" to "फ़ोन",
        "app" to "ऐप"
    )

    private fun isHindiOrHinglish(text: String): Boolean {
        if (text.any { it in '\u0900'..'\u097F' }) return true
        val words = text.lowercase(Locale.ROOT).split(Regex("[^a-z]+")).filter { it.isNotBlank() }
        if (words.isEmpty()) return false
        val hits = words.count { it in hinglishWords }
        return hits >= 1
    }

    private fun convertHinglishToDevanagariForTts(text: String): String {
        var out = text
        for ((rom, dev) in hindiTtsMap) {
            out = out.replace(Regex("\\b" + Regex.escape(rom) + "\\b", RegexOption.IGNORE_CASE), dev)
        }
        return out
    }

    fun speakNative(text: String, lang: String, pitch: Float, rate: Float) {
        if (!ttsReady) return
        val engine = tts ?: return
        val useHindi = isHindiOrHinglish(text) || lang.startsWith("hi")
        val locale = if (useHindi) Locale("hi", "IN") else Locale("en", "IN")
        val spokenText = if (useHindi) convertHinglishToDevanagariForTts(text) else text
        pickBestHumanVoice(engine, locale)
        // Warm, fluent, calm deep male voice (never English accent on Hindi!)
        val hasKnownMale = (engine.voice != null && isKnownMaleVoice(engine.voice.name))
        val malePitch = if (hasKnownMale) 0.93f else 0.80f
        engine.setPitch(malePitch.coerceIn(0.75f, 1.02f))
        engine.setSpeechRate(rate.coerceIn(0.88f, 1.05f))
        engine.speak(spokenText, TextToSpeech.QUEUE_FLUSH, null, "igris_utt")
    }

    fun stopNativeSpeech() {
        try { tts?.stop() } catch (_: Exception) {}
        runOnUiThread {
            try {
                introPlayer?.let {
                    if (it.isPlaying) it.stop()
                    it.release()
                }
            } catch (_: Exception) {}
            introPlayer = null
            try {
                edgeTtsPlayer?.let {
                    if (it.isPlaying) it.stop()
                    it.release()
                }
            } catch (_: Exception) {}
            edgeTtsPlayer = null
        }
    }

    private fun getCachedAudioFile(safeName: String): File {
        val dir = File(cacheDir, "igris_audio")
        if (!dir.exists()) dir.mkdirs()
        val out = File(dir, safeName)
        if (!out.exists() || out.length() == 0L) {
            assets.open("audio/$safeName").use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        return out
    }

    fun playAssetAudioNative(fileName: String, volume: Float, isIntro: Boolean): Boolean {
        val safeName = fileName.substringAfterLast("/")
        val vol = volume.coerceIn(0.4f, 1.0f)
        return try {
            val audioFile = getCachedAudioFile(safeName)
            runOnUiThread {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (curVol == 0) {
                        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                        // v91: respect user Media/Movie volume
                // am.setStreamVolume(AudioManager.STREAM_MUSIC, (maxVol * 0.7).toInt().coerceAtLeast(1), 0)
                        Toast.makeText(this, "IGRIS turned Media volume UP", Toast.LENGTH_SHORT).show()
                    }
                    if (isIntro) {
                        if (introPlayer?.isPlaying == true) {
                            introPlayer?.stop()
                            introPlayer?.release()
                            introPlayer = null
                            return@runOnUiThread
                        }
                        introPlayer?.release()
                        introPlayer = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                            )
                            setDataSource(audioFile.absolutePath)
                            setVolume((vol * 0.45f).coerceIn(0f, 1f), (vol * 0.45f).coerceIn(0f, 1f))
                            setOnCompletionListener {
                                it.release()
                                if (introPlayer === it) introPlayer = null
                            }
                            setOnErrorListener { mp, what, extra ->
                                mp.release()
                                if (introPlayer === mp) introPlayer = null
                                Toast.makeText(this@MainActivity, "Intro audio err: $what/$extra", Toast.LENGTH_SHORT).show()
                                true
                            }
                            prepare()
                            start()
                        }
                    } else {
                        // Polyphonic pool: allow up to 6 simultaneous overlapping SFX!
                        while (sfxPlayers.size >= 6) {
                            val oldest = sfxPlayers.removeAt(0)
                            try { oldest.stop(); oldest.release() } catch (_: Exception) {}
                        }
                        val mp = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build()
                            )
                            setDataSource(audioFile.absolutePath)
                            setVolume((vol * 0.45f).coerceIn(0f, 1f), (vol * 0.45f).coerceIn(0f, 1f))
                            setOnCompletionListener { done ->
                                sfxPlayers.remove(done)
                                try { done.release() } catch (_: Exception) {}
                            }
                            setOnErrorListener { errMp, what, extra ->
                                sfxPlayers.remove(errMp)
                                try { errMp.release() } catch (_: Exception) {}
                                Toast.makeText(this@MainActivity, "SFX audio err: $what/$extra", Toast.LENGTH_SHORT).show()
                                true
                            }
                            prepare()
                            start()
                        }
                        sfxPlayers.add(mp)
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Audio play fail: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
            true
        } catch (e: Exception) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Audio asset missing: $safeName (${e.message})", Toast.LENGTH_SHORT).show()
            }
            false
        }
    }

    fun stopAllNativeAudio() {
        runOnUiThread {
            try { introPlayer?.stop(); introPlayer?.release() } catch (_: Exception) {}
            introPlayer = null
            sfxPlayers.toList().forEach { mp ->
                try { mp.stop(); mp.release() } catch (_: Exception) {}
            }
            sfxPlayers.clear()
        }
    }

    fun startNativeListening(lang: String) {
        wakeRestartRunnable?.let { wakeHandler.removeCallbacks(it) }
        runOnUiThread {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                sendJs("window.onNativeVoiceError && window.onNativeVoiceError('SpeechRecognizer unavailable');")
                return@runOnUiThread
            }
            speechRecognizer?.destroy()
        try { igrisUiRecognizer?.destroy() } catch (_: Exception) {}
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        sendJs("window.onNativeVoiceState && window.onNativeVoiceState('listening');")
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        // Feed real mic RMS level straight to the 3D sphere animation!
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        sendJs("window.onNativeVoiceLevel && window.onNativeVoiceLevel($norm);")
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        sendJs("window.onNativeVoiceState && window.onNativeVoiceState('thinking');")
                    }
                    override fun onError(error: Int) {
                sendJs("window.igrisLog && window.igrisLog('MIC','android onError=$error','error');")
                        if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_AUDIO ||
                            error == SpeechRecognizer.ERROR_SERVER) {
                            launchSystemVoiceDialog()
                        } else {
                            Toast.makeText(this@MainActivity, "Mic error code: $error", Toast.LENGTH_SHORT).show()
                            sendJs("window.onNativeVoiceError && window.onNativeVoiceError('code:$error');")
                        }
                        if (wakeLoopActive) scheduleWakeRestart(450L)
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull() ?: ""
                        if (best.isNotBlank()) {
                            Toast.makeText(this@MainActivity, "Suna: $best", Toast.LENGTH_SHORT).show()
                        }
                        val safe = JSONObject.quote(best)
                        sendJs("window.onNativeVoiceResult && window.onNativeVoiceResult($safe);")
                        if (wakeLoopActive) scheduleWakeRestart(450L)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (lang.isBlank()) "en-IN" else lang)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                // Wait longer during soft speech pauses so user doesn't get cut off
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 450L)
            }
            speechRecognizer?.startListening(intent)
        }
    }

    private fun launchSystemVoiceDialog() { startIgrisSilentMic() }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 707 && resultCode == RESULT_OK && data != null) {
            val matches = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            val best = matches?.firstOrNull() ?: ""
            if (best.isNotBlank()) {
                Toast.makeText(this, "Suna: $best", Toast.LENGTH_SHORT).show()
                val safe = JSONObject.quote(best)
                sendJs("window.onNativeVoiceResult && window.onNativeVoiceResult($safe);")
            }
        }
        if (requestCode == 709 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            Toast.makeText(this, "PC par file bhej raha hoon...", Toast.LENGTH_SHORT).show()
            IgrisPcBridge.uploadFileUriToPc(this, uri) { reply ->
                runOnUiThread {
                    Toast.makeText(this, reply, Toast.LENGTH_LONG).show()
                }
            }
        }
        if (requestCode == IgrisUpdater.REQUEST_INSTALL_PROMPT) {
            IgrisUpdater.handleInstallPromptResult(this, resultCode)
        }
        if (wakeLoopActive) scheduleWakeRestart(450L)
    }

    fun startNativeWakeLoop(lang: String) {
        wakeLang = if (lang.isBlank()) "en-IN" else lang
        wakeLoopActive = true
        sendJs("window.onNativeWakeState && window.onNativeWakeState(true);")
        runWakeListenOnce()
    }

    fun stopNativeWakeLoop() {
        wakeLoopActive = false
        wakeRestartRunnable?.let { wakeHandler.removeCallbacks(it) }
        wakeRestartRunnable = null
        runOnUiThread {
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy()
        try { igrisUiRecognizer?.destroy() } catch (_: Exception) {} } catch (_: Exception) {}
            speechRecognizer = null
        }
        sendJs("window.onNativeWakeState && window.onNativeWakeState(false);")
    }

    private fun scheduleWakeRestart(delayMs: Long = 550L) {
        if (!wakeLoopActive) return
        wakeRestartRunnable?.let { wakeHandler.removeCallbacks(it) }
        val r = Runnable {
            if (wakeLoopActive) runWakeListenOnce()
        }
        wakeRestartRunnable = r
        wakeHandler.postDelayed(r, delayMs)
    }

    private fun runWakeListenOnce() {
        runOnUiThread {
            if (!wakeLoopActive) return@runOnUiThread
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                wakeLoopActive = false
                sendJs("window.onNativeWakeError && window.onNativeWakeError('SpeechRecognizer unavailable');")
                return@runOnUiThread
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                wakeLoopActive = false
                sendJs("window.onNativeWakeError && window.onNativeWakeError('Mic permission missing');")
                return@runOnUiThread
            }
            try { speechRecognizer?.destroy()
        try { igrisUiRecognizer?.destroy() } catch (_: Exception) {} } catch (_: Exception) {}
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        sendJs("window.onNativeVoiceState && window.onNativeVoiceState('listening');")
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        sendJs("window.onNativeVoiceLevel && window.onNativeVoiceLevel($norm);")
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                sendJs("window.igrisLog && window.igrisLog('MIC','android onError=$error','error');")
                        if (!wakeLoopActive) return
                        // Normal silence/no-match errors: silently restart loop!
                        if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT) {
                            scheduleWakeRestart(1200L)
                        } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                            wakeLoopActive = false
                            sendJs("window.onNativeWakeError && window.onNativeWakeError('Mic permission denied');")
                        } else {
                            scheduleWakeRestart(1500L)
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull() ?: ""
                        if (best.isNotBlank()) {
                            val safe = JSONObject.quote(best)
                            sendJs("window.onNativeWakeHeard && window.onNativeWakeHeard($safe);")
                        }
                        if (wakeLoopActive) scheduleWakeRestart(1200L)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, wakeLang)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1400L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 800L)
            }
            try {
                speechRecognizer?.startListening(intent)
            } catch (_: Exception) {
                scheduleWakeRestart(1000L)
            }
        }
    }

    internal fun sendJs(js: String) {
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun requestIgrisPermissions() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            needed.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }
    }

    private var wasWakeActiveBeforePause = false

    override fun onPause() {
        super.onPause()
        wasWakeActiveBeforePause = wakeLoopActive
        if (wakeLoopActive) {
            wakeRestartRunnable?.let { wakeHandler.removeCallbacks(it) }
            try { speechRecognizer?.cancel() } catch (_: Exception) {}
            try { speechRecognizer?.destroy()
        try { igrisUiRecognizer?.destroy() } catch (_: Exception) {} } catch (_: Exception) {}
            speechRecognizer = null
        }
    }

    private fun isDeviceLocked(): Boolean {
        return try {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager
            km.isKeyguardLocked
        } catch (_: Exception) {
            false
        }
    }

    override fun onStart() {
        super.onStart()
        if (isDeviceLocked()) {
            moveTaskToBack(true)
        }
    }

    override fun onResume() {
        super.onResume()
        if (isDeviceLocked()) {
            moveTaskToBack(true)
            return
        }
        IgrisUpdater.checkPendingInstallCancelOnResume(this)
        if (wasWakeActiveBeforePause && wakeLoopActive) {
            scheduleWakeRestart(900L)
        }
        // Zero-friction foreground auto-update (30m cooldown, orb/call/lock safe, respects toggle)
        wakeHandler.postDelayed({
            if (!isFinishing && !isDestroyed && !isDeviceLocked() &&
                !IgrisWakeService.orbActive && !IgrisCallAnnouncer.isCallSessionActive() &&
                IgrisUpdater.isAutoUpdateEnabled(this)
            ) {
                IgrisUpdater.checkAndUpdate(
                    this,
                    isAuto = true,
                    onUiReady = { _ ->
                        runOnUiThread {
                            sendJs("window.onIgrisUiUpdateReady && window.onIgrisUiUpdateReady();")
                        }
                    },
                    onStatus = { msg ->
                        runOnUiThread {
                            val q = JSONObject.quote(msg)
                            sendJs("window.onIgrisUpdateStatus && window.onIgrisUpdateStatus($q);")
                        }
                    }
                )
            }
        }, 3500L)
    }

    
    
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleWakeIntent(intent)
    }

    private fun handleWakeIntent(intent: Intent?) {
        if (intent?.getBooleanExtra("from_wake_word", false) != true) return
        if (isDeviceLocked()) {
            moveTaskToBack(true)
            return
        }
        val text = intent.getStringExtra("wake_text")?.trim().orEmpty()
        val hasCmd = text.replace(Regex("(?<![a-z])(arise|a rise|igris|igrees|egres|egris|iris|agree)(?![a-z])"), "").trim().isNotEmpty()
        if (hasCmd) {
            Toast.makeText(this, "Command: $text", Toast.LENGTH_SHORT).show()
            pendingWakeText = text
            deliverWakeText()
        } else {
            Toast.makeText(this, "IGRIS ready — command bolo!", Toast.LENGTH_SHORT).show()
            Handler(Looper.getMainLooper()).postDelayed({
                launchSystemVoiceDialog()
            }, 400L)
        }
    }

    private fun deliverWakeText() {
        val text = pendingWakeText ?: return
        if (!pageReady) return
        pendingWakeText = null
        sendJs("window.onNativeWakeHeard && window.onNativeWakeHeard(${JSONObject.quote(text)});")
    }


    private fun pickIgrisDeepVoice(text: String) {
        try {
            val engine = tts ?: return
            val hasDevanagari = text.any { it in '\u0900'..'\u097F' }
            val lower = text.lowercase(Locale.ROOT)
            val hinglishHints = listOf("haan", "bhai", "boss", "karo", "mera", "tera", "nahi", "kya", "hai", "hoon", "batao", "sun", "aaj", "abhi", "thik", "mast")
            val isHindi = hasDevanagari || hinglishHints.any { Regex("\\b$it\\b").containsMatchIn(lower) }
            val targetLocale = if (isHindi) Locale("hi", "IN") else Locale("en", "GB")
            val res = engine.setLanguage(targetLocale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale("en", "IN"))
            }
            val voices = engine.voices ?: return
            val femaleHints = listOf("hia", "cfn", "ahp", "cxx", "ena", "female", "woman", "sfg", "gba", "gbc")
            val malePrefs = listOf("hie", "hid", "gbb", "gbd", "ene", "end", "tpd", "iom", "iol", "male")
            val lang = targetLocale.language.lowercase(Locale.ROOT)
            val candidates = voices.filter {
                it.locale.language.lowercase(Locale.ROOT) == lang &&
                femaleHints.none { f -> it.name.lowercase(Locale.ROOT).contains(f) }
            }
            val best = candidates.firstOrNull { v ->
                malePrefs.any { mp -> v.name.lowercase(Locale.ROOT).contains(mp) }
            } ?: candidates.firstOrNull()
            if (best != null) engine.voice = best
        } catch (_: Exception) {}
    }

    private fun shapeIgrisCadence(raw: String): String {
        return raw.replace("!", ".")
            .replace(" — ", ", ")
            .replace("...", ", ")
            .trim()
    }


    private var igrisUiRecognizer: SpeechRecognizer? = null

    private fun startIgrisSilentMic() {
        runOnUiThread {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                    sendJs("window.onIgrisMicState && window.onIgrisMicState('done', '');")
                    return@runOnUiThread
                }
                igrisUiRecognizer?.destroy()
                igrisUiRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                    setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            sendJs("window.onIgrisMicState && window.onIgrisMicState('listening', 'Sun raha hoon boss...');")
                        }
                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {
                            sendJs("window.onIgrisMicLevel && window.onIgrisMicLevel($rmsdB);")
                        }
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {
                            sendJs("window.onIgrisMicState && window.onIgrisMicState('processing', 'Samajh raha hoon...');")
                        }
                        override fun onError(error: Int) {
                sendJs("window.igrisLog && window.igrisLog('MIC','android onError=$error','error');")
                            val label = when (error) {
                                3 -> "Mic audio err"
                                6 -> "Timeout"
                                7 -> "No speech heard"
                                8 -> "Mic busy"
                                9 -> "Mic permission denied"
                                else -> "Mic err $error"
                            }
                            Toast.makeText(this@MainActivity, label, Toast.LENGTH_SHORT).show()
                            sendJs("window.onIgrisMicState && window.onIgrisMicState('close', '');")
                        }
                        override fun onResults(results: Bundle?) {
                            val best = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                            sendJs("window.onIgrisMicState && window.onIgrisMicState('done', ${JSONObject.quote(best)});")
                        }
                        override fun onPartialResults(partialResults: Bundle?) {
                            val p = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty().trim()
                            if (p.isNotEmpty()) {
                                sendJs("window.onIgrisMicState && window.onIgrisMicState('partial', ${JSONObject.quote(p)});")
                            }
                        }
                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })
                }
                val ri = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "hi-IN")
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                }
                sendJs("window.onIgrisMicState && window.onIgrisMicState('listening', 'Bolo boss...');")
                igrisUiRecognizer?.startListening(ri)
            } catch (_: Exception) {
                sendJs("window.onIgrisMicState && window.onIgrisMicState('close', '');")
            }
        }
    }

    internal fun cancelIgrisSilentMic() {
        runOnUiThread {
            try { igrisUiRecognizer?.stopListening(); igrisUiRecognizer?.destroy(); igrisUiRecognizer = null } catch (_: Exception) {}
            sendJs("window.onIgrisMicState && window.onIgrisMicState('close', '');")
        }
    }

    override fun onDestroy() {
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}

        super.onDestroy()
        speechRecognizer?.destroy()
        try { igrisUiRecognizer?.destroy() } catch (_: Exception) {}
        try { introPlayer?.release() } catch (_: Exception) {}
        sfxPlayers.toList().forEach { try { it.release() } catch (_: Exception) {} }; sfxPlayers.clear()
        tts?.shutdown()
    }

    class CoreBridge(private val act: MainActivity) {
        @JavascriptInterface
        fun ask(id: String, baseUrl: String, port: String, key: String, order: String, mute: Boolean) {
            Thread {
                val answer = try {
                    JarvisCoreClient.ask(baseUrl, port, key, order, mute).orEmpty()
                } catch (e: Exception) {
                    android.util.Log.w("IGRIS_CORE", "core ask failed: ${e.message}")
                    ""
                }
                act.runOnUiThread {
                    act.sendJs("window.onCoreAnswer && window.onCoreAnswer(${JSONObject.quote(id)}, ${JSONObject.quote(answer)});")
                }
            }.start()
        }
    }



    class IgrisBridge(private val act: MainActivity) {
        @android.webkit.JavascriptInterface
        fun startChessOverlay() {
            act.runOnUiThread { ChessOverlayService.start(act) }
        }
        @android.webkit.JavascriptInterface
        fun showChessArrow(fromUci: String, replyUci: String, caption: String) {
            val i = android.content.Intent(act, ChessOverlayService::class.java).apply {
                action = ChessOverlayService.ACTION_SHOW_ARROW
                putExtra("fromUci", fromUci)
                putExtra("replyUci", replyUci)
                putExtra("caption", caption)
            }
            act.runOnUiThread { act.startService(i) }
        }
        @android.webkit.JavascriptInterface
        fun stopChessOverlay() {
            act.runOnUiThread { act.stopService(android.content.Intent(act, ChessOverlayService::class.java)) }
        }
        @android.webkit.JavascriptInterface
        fun analyzeChessFen(fen: String, force: Boolean) {
            val i = android.content.Intent(act, ChessOverlayService::class.java).apply {
                action = ChessOverlayService.ACTION_ANALYZE_FEN
                putExtra("fen", fen)
                putExtra("force", force)
            }
            act.runOnUiThread {
                try {
                    androidx.core.content.ContextCompat.startForegroundService(act, i)
                } catch (_: Exception) {}
            }
        }
        @android.webkit.JavascriptInterface
        fun speakChessHint() {
            val i = android.content.Intent(act, ChessOverlayService::class.java).apply {
                action = ChessOverlayService.ACTION_VOICE_HINT
            }
            act.runOnUiThread {
                try {
                    androidx.core.content.ContextCompat.startForegroundService(act, i)
                } catch (_: Exception) {}
            }
        }


        @JavascriptInterface
        fun getWeatherAlert(): String {
            return try { IgrisWeatherReceiver.getConfigJson(act) } catch (_: Exception) { "{}" }
        }

        @JavascriptInterface
        fun setWeatherAlert(enabled: Boolean, hour: Int, minute: Int, city: String): String {
            return try { IgrisWeatherReceiver.saveAndApply(act, enabled, hour, minute, city) } catch (e: Exception) { "Error: ${e.message}" }
        }

        @JavascriptInterface
        fun testWeatherAlert() {
            try { IgrisWeatherReceiver.triggerTestNow(act) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun startUiTask(goal: String, groqApiKey: String) {
            try { IgrisUiOperator.runTask(act, goal, groqApiKey) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun stopUiTask() {
            try { IgrisUiOperator.stop() } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setGroqKey(key: String) {
            try {
                act.getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, Context.MODE_PRIVATE)
                    .edit()
                    .putString(IgrisReplyOverlayService.KEY_GROQ, key.trim())
                    .apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setGeminiKey(key: String) {
            try {
                act.getSharedPreferences(IgrisReplyOverlayService.PREFS_KEY, Context.MODE_PRIVATE)
                    .edit()
                    .putString(ChessVisionReader.KEY_GEMINI, key.trim())
                    .apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun classifyIntent(text: String): String {
            return try { IgrisLocalIntentClassifier.classify(text) } catch (_: Exception) { "CHAT" }
        }

        @JavascriptInterface
        fun getRecentNotifications(): String {
            return try { IgrisNotificationListener.getRecentJson() } catch (_: Exception) { "[]" }
        }

        @JavascriptInterface
        fun researchQuery(query: String): String {
            return try { IgrisResearchEngine.search(act, query) } catch (e: Exception) { "Error: ${e.message}" }
        }

        @JavascriptInterface
        fun getBuildNumber(): Int = IgrisUpdater.getInstalledBuild(act)

        @JavascriptInterface
        fun setAutoUpdateEnabled(enabled: Boolean) {
            IgrisUpdater.setAutoUpdateEnabled(act, enabled)
        }

        @JavascriptInterface
        fun isAutoUpdateEnabled(): Boolean = IgrisUpdater.isAutoUpdateEnabled(act)

        @JavascriptInterface
        fun checkAutoUpdateIfDue() {
            if (!IgrisUpdater.isAutoUpdateEnabled(act)) return
            IgrisUpdater.checkAndUpdate(
                act,
                isAuto = true,
                onUiReady = { _ ->
                    act.runOnUiThread {
                        act.sendJs("window.onIgrisUiUpdateReady && window.onIgrisUiUpdateReady();")
                    }
                },
                onStatus = { msg ->
                    act.runOnUiThread {
                        val q = org.json.JSONObject.quote(msg)
                        act.sendJs("window.onIgrisUpdateStatus && window.onIgrisUpdateStatus($q);")
                    }
                }
            )
        }

        @JavascriptInterface
        fun applyPendingUiUpdate() {
            val url = IgrisUpdater.getStartUrl(act)
            act.runOnUiThread {
                try {
                    act.webView.loadUrl(url)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun checkGitHubUpdate() {
            IgrisUpdater.checkAndUpdate(act) { msg ->
                act.runOnUiThread {
                    try {
                        val q = org.json.JSONObject.quote(msg)
                        var wv: android.webkit.WebView? = null
                        val stack = java.util.ArrayDeque<android.view.View>()
                        act.window?.decorView?.let { stack.add(it) }
                        while (stack.isNotEmpty() && wv == null) {
                            val v = stack.removeFirst()
                            if (v is android.webkit.WebView) { wv = v; break }
                            if (v is android.view.ViewGroup) {
                                for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
                            }
                        }
                        if (wv != null) {
                            wv.evaluateJavascript("window.onIgrisUpdateStatus && window.onIgrisUpdateStatus($q);", null)
                        } else {
                            android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    } catch (_: Exception) {
                        android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun quickUpdateUi() {
            val findWv: () -> android.webkit.WebView? = {
                var wv: android.webkit.WebView? = null
                val stack = java.util.ArrayDeque<android.view.View>()
                act.window?.decorView?.let { stack.add(it) }
                while (stack.isNotEmpty() && wv == null) {
                    val v = stack.removeFirst()
                    if (v is android.webkit.WebView) { wv = v; break }
                    if (v is android.view.ViewGroup) {
                        for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
                    }
                }
                wv
            }
            IgrisUpdater.updateLiveHtml(act, { msg ->
                act.runOnUiThread {
                    val q = org.json.JSONObject.quote(msg)
                    val wv = findWv()
                    if (wv != null) wv.evaluateJavascript("window.onIgrisUpdateStatus && window.onIgrisUpdateStatus($q);", null)
                    else android.widget.Toast.makeText(act, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            }, { newUrl ->
                if (newUrl != null) {
                    act.runOnUiThread {
                        findWv()?.loadUrl(newUrl)
                    }
                }
            })
        }

        @JavascriptInterface
        fun resetUiToBuiltin() {
            val url = IgrisUpdater.resetLiveHtml(act)
            act.runOnUiThread {
                var wv: android.webkit.WebView? = null
                val stack = java.util.ArrayDeque<android.view.View>()
                act.window?.decorView?.let { stack.add(it) }
                while (stack.isNotEmpty() && wv == null) {
                    val v = stack.removeFirst()
                    if (v is android.webkit.WebView) { wv = v; break }
                    if (v is android.view.ViewGroup) {
                        for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
                    }
                }
                wv?.loadUrl(url)
            }
        }

        @JavascriptInterface
        fun getOrbVoiceLog(): String {
            return try {
                act.getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    .getString("entries", "") ?: ""
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun clearOrbVoiceLog() {
            try {
                act.getSharedPreferences("igris_voice_log", android.content.Context.MODE_PRIVATE)
                    .edit().remove("entries").apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun tryReflex(text: String): String {
            return try { IgrisReflexRouter.tryHandle(act, text) ?: "" } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun askGeminiNative(id: String, apiKey: String, sysPrompt: String, userPrompt: String) {
            Thread {
                val models = listOf("gemini-flash-latest", "gemini-2.5-flash", "gemini-2.0-flash-lite", "gemini-1.5-flash-latest", "gemini-1.5-flash")
                var reply = ""
                var lastErr = ""
                for (mdl in models) {
                    try {
                        val encKey = java.net.URLEncoder.encode(apiKey.trim(), "UTF-8")
                        val u = "https://generativelanguage.googleapis.com/v1beta/models/$mdl:generateContent?key=$encKey"
                        val conn = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                            requestMethod = "POST"
                            connectTimeout = 9000
                            readTimeout = 15000
                            doOutput = true
                            setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        }
                        val body = JSONObject()
                            .put("system_instruction", JSONObject().put("parts", org.json.JSONArray().put(JSONObject().put("text", sysPrompt))))
                            .put("contents", org.json.JSONArray().put(JSONObject().put("role", "user").put("parts", org.json.JSONArray().put(JSONObject().put("text", userPrompt)))))
                        conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        if (code in 200..299) {
                            val txt = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                            conn.disconnect()
                            val ans = JSONObject(txt).optJSONArray("candidates")?.optJSONObject(0)
                                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optString("text").orEmpty().trim()
                            if (ans.isNotEmpty()) { reply = ans; break }
                        } else {
                            lastErr = "$mdl HTTP $code"
                            conn.disconnect()
                        }
                    } catch (e: Exception) {
                        lastErr = e.message ?: "error"
                    }
                }
                act.runOnUiThread {
                    if (reply.isEmpty() && lastErr.isNotEmpty()) {
                        Toast.makeText(act, "Gemini fail: $lastErr", Toast.LENGTH_LONG).show()
                    }
                    act.sendJs("window.onGeminiNative && window.onGeminiNative(${JSONObject.quote(id)}, ${JSONObject.quote(reply)}, ${JSONObject.quote(lastErr)});")
                }
            }.start()
        }


        @JavascriptInterface
        fun smartSearchMulti(id: String, rawQuery: String) {
            Thread {
                fun fetchUrl(urlStr: String): String {
                    return try {
                        val c = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 6000
                            readTimeout = 6000
                            setRequestProperty("User-Agent", "IgrisAssistant/1.0")
                        }
                        if (c.responseCode !in 200..299) { c.disconnect(); return "" }
                        val s = c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        c.disconnect()
                        s
                    } catch (_: Exception) { "" }
                }
                val q = rawQuery.trim()
                val enc = java.net.URLEncoder.encode(q, "UTF-8")
                val slug = java.net.URLEncoder.encode(q.replace(" ", "_"), "UTF-8")
                val arr = org.json.JSONArray()
                // 1) Hindi Wikipedia
                try {
                    val hiJson = fetchUrl("https://hi.wikipedia.org/api/rest_v1/page/summary/$slug")
                    if (hiJson.isNotBlank()) {
                        val ext = JSONObject(hiJson).optString("extract").trim()
                        if (ext.length > 25) arr.put(JSONObject().put("src", "hi_wiki").put("text", ext))
                    }
                } catch (_: Exception) {}
                // 2) English Wikipedia
                try {
                    val enJson = fetchUrl("https://en.wikipedia.org/api/rest_v1/page/summary/$slug")
                    if (enJson.isNotBlank()) {
                        val ext = JSONObject(enJson).optString("extract").trim()
                        if (ext.length > 25) arr.put(JSONObject().put("src", "en_wiki").put("text", ext))
                    }
                } catch (_: Exception) {}
                // 3) DuckDuckGo Instant Answer
                try {
                    val ddgJson = fetchUrl("https://api.duckduckgo.com/?q=$enc&format=json&no_html=1&skip_disambig=1")
                    if (ddgJson.isNotBlank()) {
                        val obj = JSONObject(ddgJson)
                        val abs = obj.optString("AbstractText").ifBlank { obj.optString("Answer") }.trim()
                        if (abs.length > 20) arr.put(JSONObject().put("src", "ddg").put("text", abs))
                    }
                } catch (_: Exception) {}
                // 4) Google News RSS top hit
                try {
                    val xml = fetchUrl("https://news.google.com/rss/search?q=$enc&hl=en-IN&gl=IN&ceid=IN:en")
                    val title = Regex("<item>[\\s\\S]*?(?:<title><!\\[CDATA\\[([\\s\\S]*?)\\]\\]></title>|<title>([\\s\\S]*?)</title>)")
                        .find(xml)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty()
                        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").trim()
                    if (title.length > 20) arr.put(JSONObject().put("src", "news").put("text", "Latest news: $title"))
                } catch (_: Exception) {}
                val out = arr.toString()
                val cnt = arr.length()
                act.runOnUiThread {
                    Toast.makeText(act, if (cnt > 0) "Info found ($cnt) for: $q" else "No web info for: $q", Toast.LENGTH_SHORT).show()
                    act.sendJs("window.onSmartSearch && window.onSmartSearch(${JSONObject.quote(id)}, ${JSONObject.quote(out)});")
                }
            }.start()
        }

        @JavascriptInterface
        fun cancelSilentMic() { act.cancelIgrisSilentMic() }


        @JavascriptInterface
        fun fetchRssNews(id: String, feedUrl: String) {
            act.sendJs("window.igrisLog && window.igrisLog('NEWS','fetchRssNews start','info');")
            Thread {
                // News fallback chain: requested feed -> Google News IN -> Times of India
                val candidates = listOf(
                    feedUrl,
                    "https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en",
                    "https://timesofindia.indiatimes.com/rssfeedstopstories.cms"
                ).distinct()
                var items = emptyList<String>()
                var lastErr = ""
                for (u in candidates) {
                    try {
                        val conn = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                            connectTimeout = 7000
                            readTimeout = 7000
                            setRequestProperty("User-Agent", "Mozilla/5.0 IgrisAssistant/1.0")
                        }
                        if (conn.responseCode in 200..299) {
                            val xml = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                            conn.disconnect()
                            val parsed = Regex("<item>([\\s\\S]*?)</item>").findAll(xml).take(6).map { im ->
                                val block = im.groupValues[1]
                                Regex("<title><!\\[CDATA\\[([\\s\\S]*?)\\]\\]></title>|<title>([\\s\\S]*?)</title>")
                                    .find(block)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty()
                                    .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                                    .replace(Regex("\\s+-\\s+[^-]+$"), "").trim()
                            }.filter { it.length > 10 }.take(5).toList()
                            if (parsed.isNotEmpty()) { items = parsed; break }
                        } else {
                            lastErr = "HTTP ${conn.responseCode}"
                            conn.disconnect()
                        }
                    } catch (e: Exception) {
                        lastErr = e.message ?: "network error"
                    }
                }
                val resultJson = org.json.JSONArray(items).toString()
                act.runOnUiThread {
                    Toast.makeText(
                        act,
                        if (items.isNotEmpty()) "News loaded (${items.size})" else "News failed: $lastErr",
                        Toast.LENGTH_SHORT
                    ).show()
                    act.sendJs("window.onRssNews && window.onRssNews(${JSONObject.quote(id)}, ${JSONObject.quote(resultJson)});")
                }
            }.start()
        }

        @JavascriptInterface
        fun openEmailCompose(toAddr: String, subject: String, body: String) {
            act.runOnUiThread {
                try {
                    val intent = Intent(Intent.ACTION_SENDTO).apply {
                        data = android.net.Uri.parse("mailto:${toAddr.trim()}")
                        if (subject.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, subject)
                        if (body.isNotBlank()) putExtra(Intent.EXTRA_TEXT, body)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    act.startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(act, "Email app nahi mila", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openSystemSetting(kind: String) {
            act.runOnUiThread {
                try {
                    val action = when (kind.lowercase(Locale.ROOT)) {
                        "wifi" -> android.provider.Settings.ACTION_WIFI_SETTINGS
                        "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
                        "sound" -> android.provider.Settings.ACTION_SOUND_SETTINGS
                        "display" -> android.provider.Settings.ACTION_DISPLAY_SETTINGS
                        "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
                        else -> android.provider.Settings.ACTION_SETTINGS
                    }
                    act.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) {
                    Toast.makeText(act, "Setting open nahi hui", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun speak(text: String) {
            speakEmo(text, 0.80f, 0.94f)
        }

        @JavascriptInterface
        fun speakEmo(text: String, pitch: Float, rate: Float) {
            val clean = text.trim()
            if (clean.isEmpty()) return
            act.runOnUiThread {
                try {
                    if (act.tts == null) {
                        act.tts = TextToSpeech(act, act)
                    }
                    if (!act.ttsReady) {
                        Handler(Looper.getMainLooper()).postDelayed({
                            try {
                                act.tts?.setPitch(pitch.coerceIn(0.75f, 1.25f))
                                act.tts?.setSpeechRate(rate.coerceIn(0.75f, 1.25f))
                                act.tts?.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "igris_tts")
                            } catch (_: Exception) {}
                        }, 600L)
                        return@runOnUiThread
                    }
                    act.pickIgrisDeepVoice(clean)
                    val shaped = act.shapeIgrisCadence(clean)
                    act.tts?.setPitch((pitch - 0.08f).coerceIn(0.72f, 1.02f))
                    act.tts?.setSpeechRate((rate - 0.04f).coerceIn(0.84f, 1.06f))
                    act.tts?.speak(shaped, TextToSpeech.QUEUE_FLUSH, null, "igris_tts")
                } catch (e: Exception) {
                    Toast.makeText(act, "TTS err: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        private val ctx: Context get() = act

        @JavascriptInterface
        fun speakHuman(text: String, lang: String, pitch: Float, rate: Float) {
            act.speakNative(text, lang, pitch, rate)
        }

        @JavascriptInterface
        fun stopSpeaking() { act.stopNativeSpeech() }

        @JavascriptInterface
        fun getCallAnnouncerPrefs(): String {
            return try {
                IgrisCallAnnouncer.getPrefsJson(ctx)
            } catch (_: Exception) {
                """{"enabled":true,"includeVibrate":false,"voiceActions":true,"autoSpeaker":true,"busySms":false,"quietHours":false,"quietStart":23,"quietEnd":7,"notifAccess":false,"hasSmsPerm":false,"hasAnswerPerm":false}"""
            }
        }

        @JavascriptInterface
        fun setCallAnnouncerPrefs(enabled: Boolean, includeVibrate: Boolean) {
            try { IgrisCallAnnouncer.setPrefs(ctx, enabled, includeVibrate) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun setCallAnnouncerConfig(json: String) {
            try {
                val o = JSONObject(json)
                val busySms = o.optBoolean("busySms", false)
                IgrisCallAnnouncer.setPrefs(
                    ctx,
                    enabled = o.optBoolean("enabled", true),
                    includeVibrate = o.optBoolean("includeVibrate", false),
                    voiceActions = o.optBoolean("voiceActions", true),
                    autoSpeaker = o.optBoolean("autoSpeaker", true),
                    busySms = busySms,
                    quietHours = o.optBoolean("quietHours", false),
                    quietStart = o.optInt("quietStart", 23),
                    quietEnd = o.optInt("quietEnd", 7)
                )
                if (busySms && ContextCompat.checkSelfPermission(ctx, Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
                    act.runOnUiThread {
                        try {
                            ActivityCompat.requestPermissions(act, arrayOf(Manifest.permission.SEND_SMS), 112)
                        } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun getMissedCallsSummary(): String {
            return try {
                IgrisCallAnnouncer.formatMissedCallsSummary(IgrisCallAnnouncer.getMissedCalls(ctx), 5)
            } catch (_: Exception) {
                "Missed calls padhne me error aaya."
            }
        }

        @JavascriptInterface
        fun clearMissedCalls(): String {
            return try {
                IgrisCallAnnouncer.clearMissedCalls(ctx)
                "Missed calls list clear kar di."
            } catch (_: Exception) {
                "Clear failed."
            }
        }

        @JavascriptInterface
        fun dialLastMissedCallback(): String {
            return try {
                IgrisCallAnnouncer.dialLastMissedCallback(ctx)
            } catch (_: Exception) {
                "Callback dialer open nahi hua."
            }
        }

        @JavascriptInterface
        fun openNotificationAccessSettings() {
            act.runOnUiThread {
                try {
                    act.startActivity(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(act, "Notification Access settings open nahi hui", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun testCallAnnouncer() {
            try { IgrisCallAnnouncer.testAnnounce(ctx) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun playAssetAudio(fileName: String, volume: Float, isIntro: Boolean): Boolean {
            return act.playAssetAudioNative(fileName, volume, isIntro)
        }

        @JavascriptInterface
        fun stopAllAudio() { act.stopAllNativeAudio() }

        @JavascriptInterface
        fun startNativeVoice(lang: String) { act.startNativeListening(lang) }

        @JavascriptInterface
        fun startSystemVoice() { act.launchSystemVoiceDialog() }

        @JavascriptInterface
        fun startNativeWake(lang: String) { act.startNativeWakeLoop(lang) }

        @JavascriptInterface
        fun stopNativeWake() { act.stopNativeWakeLoop() }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = IgrisAccessibilityService.instance != null

        @JavascriptInterface
        fun openTtsSettings() {
            val intent = Intent("com.android.settings.TTS_SETTINGS").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }

        @JavascriptInterface
        fun setVolume(pct: Int): String {
            return try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                val target = ((pct.coerceIn(0, 100) / 100f) * maxVol).toInt()
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                "OK: Volume ${pct.coerceIn(0, 100)}%"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun openSetting(kind: String): String {
            return try {
                val action = when (kind) {
                    "wifi" -> Settings.ACTION_WIFI_SETTINGS
                    "bt" -> Settings.ACTION_BLUETOOTH_SETTINGS
                    "dnd" -> Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS
                    else -> Settings.ACTION_SETTINGS
                }
                val intent = Intent(action).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
                ctx.startActivity(intent)
                "OK: Opened $kind settings"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun testBeep(): String {
            return try {
                val tg = android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 100)
                tg.startTone(android.media.ToneGenerator.TONE_PROP_BEEP2, 180)
                "OK: Beep played"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun setTorch(on: Boolean): String {
            return try {
                val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val camId = cm.cameraIdList.firstOrNull { id ->
                    cm.getCameraCharacteristics(id).get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: cm.cameraIdList.firstOrNull() ?: return "ERR: no flash camera"
                cm.setTorchMode(camId, on)
                if (on) "OK: Torch ON" else "OK: Torch OFF"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun isCallRinging(): Boolean = IgrisCallReceiver.isRinging

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun answerCall(): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    return try {
                        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                        tm.acceptRingingCall()
                        "OK: Call answered via TelecomManager"
                    } catch (e: Exception) {
                        fallbackAnswerByAccessibility(e.message ?: "unknown")
                    }
                }
            }
            return fallbackAnswerByAccessibility("ANSWER_PHONE_CALLS permission missing")
        }

        @SuppressLint("MissingPermission")
        @JavascriptInterface
        fun rejectCall(): String {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    return try {
                        val tm = ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
                        val ended = tm.endCall()
                        if (ended) "OK: Call rejected/ended" else fallbackRejectByAccessibility("endCall returned false")
                    } catch (e: Exception) {
                        fallbackRejectByAccessibility(e.message ?: "unknown")
                    }
                }
            }
            return fallbackRejectByAccessibility("Android 9+ / permission required")
        }

        private fun fallbackAnswerByAccessibility(reason: String): String {
            val svc = IgrisAccessibilityService.instance ?: return "ERR: $reason (Accessibility OFF)"
            val ok = svc.clickByText("Answer") || svc.clickByText("Accept")
            return if (ok) "OK: Call answered via Accessibility tap" else "ERR: Answer button nahi mila ($reason)"
        }

        private fun fallbackRejectByAccessibility(reason: String): String {
            val svc = IgrisAccessibilityService.instance ?: return "ERR: $reason (Accessibility OFF)"
            val ok = svc.clickByText("Decline") || svc.clickByText("Reject") || svc.clickByText("End")
            return if (ok) "OK: Call rejected via Accessibility tap" else "ERR: Decline button nahi mila ($reason)"
        }

        @JavascriptInterface
        fun openApp(appName: String): String {
            val q = appName.trim().lowercase(Locale.ROOT)
                .replace(Regex("\\b(app|application|ko|the)\\b"), "")
                .trim()
        if (q.isBlank()) return "ERR: App naam khali hai."
            val known = mapOf(
                "whatsapp" to "com.whatsapp",
                "wa" to "com.whatsapp",
                "whatsapp business" to "com.whatsapp.w4b",
                "youtube" to "com.google.android.youtube",
                "yt" to "com.google.android.youtube",
                "youtube music" to "com.google.android.apps.youtube.music",
                "instagram" to "com.instagram.android",
                "insta" to "com.instagram.android",
                "chrome" to "com.android.chrome",
                "google" to "com.google.android.googlequicksearchbox",
                "spotify" to "com.spotify.music",
                "telegram" to "org.telegram.messenger",
                "maps" to "com.google.android.apps.maps",
                "google maps" to "com.google.android.apps.maps",
                "gmail" to "com.google.android.gm",
                "facebook" to "com.facebook.katana",
                "fb" to "com.facebook.katana",
                "snapchat" to "com.snapchat.android",
                "snap" to "com.snapchat.android",
                "netflix" to "com.netflix.mediaclient",
                "flipkart" to "com.flipkart.android",
                "amazon" to "in.amazon.mShop.android.shopping",
                "paytm" to "net.one97.paytm",
                "phonepe" to "com.phonepe.app",
                "gpay" to "com.google.android.apps.nbu.paisa.user",
                "google pay" to "com.google.android.apps.nbu.paisa.user",
                "termux" to "com.termux",
                "github" to "com.github.android",
                "play store" to "com.android.vending",
                "playstore" to "com.android.vending",
                "photos" to "com.google.android.apps.photos",
                "gallery" to "com.google.android.apps.photos",
                "calendar" to "com.google.android.calendar",
                "contacts" to "com.google.android.contacts",
                "messages" to "com.google.android.apps.messaging",
                "sms" to "com.google.android.apps.messaging",
                "files" to "com.google.android.apps.nbu.files",
                "calculator" to "com.google.android.calculator",
                "calc" to "com.google.android.calculator",
                "clock" to "com.google.android.deskclock",
                "alarm" to "com.google.android.deskclock",
                "notes" to "com.google.android.keep",
                "keep" to "com.google.android.keep",
                "drive" to "com.google.android.apps.docs",
                "settings" to "com.android.settings"
            )
            return try {
                if (q == "camera" || q == "cam") {
                    val cam = Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    }
                    ctx.startActivity(cam)
                    return "OK: Camera khol diya!"
                }
                if (q == "phone" || q == "dialer" || q == "call app") {
                    val dial = Intent(Intent.ACTION_DIAL).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(dial)
                    return "OK: Phone dialer khol diya!"
                }
                if (q == "settings" || q == "setting") {
                    ctx.startActivity(Intent(Settings.ACTION_SETTINGS).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) })
                    return "OK: Settings khol diya!"
                }
                val pm = ctx.packageManager
                // 1) Try known package map first
                val pkg = known[q] ?: known.entries.firstOrNull { q.contains(it.key) || it.key.contains(q) }?.value
                if (pkg != null) {
                    val li = pm.getLaunchIntentForPackage(pkg)
                    if (li != null) {
                        li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        ctx.startActivity(li)
                        return "OK: ${appName.trim()} khol diya!"
                    }
                }
                // 2) Android 11+ safe launcher query: search ALL visible installed launcher apps by label or package!
                val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolved = pm.queryIntentActivities(mainIntent, 0)
                val exact = resolved.firstOrNull {
                    it.loadLabel(pm).toString().trim().lowercase(Locale.ROOT) == q
                } ?: resolved.firstOrNull {
                    val lbl = it.loadLabel(pm).toString().trim().lowercase(Locale.ROOT)
                    lbl.contains(q) || (q.length >= 4 && q.contains(lbl))
                } ?: resolved.firstOrNull {
                    it.activityInfo.packageName.lowercase(Locale.ROOT).contains(q)
                }
                if (exact != null) {
                    val ai = exact.activityInfo
                    val launch = Intent(Intent.ACTION_MAIN).apply {
                        addCategory(Intent.CATEGORY_LAUNCHER)
                        setClassName(ai.packageName, ai.name)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                    }
                    ctx.startActivity(launch)
                    return "OK: ${exact.loadLabel(pm)} khol diya!"
                }
                "ERR: '$appName' phone me nahi mila"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun openUrl(url: String): String {
            return try {
                val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(i)
                "OK: Link khol diya!"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun tapText(label: String): Boolean {
            val svc = IgrisAccessibilityService.instance ?: return false
            if (IgrisAccessibilityService.stopRequested) return false
            return svc.clickByText(label)
        }

        @JavascriptInterface
        fun goHome(): Boolean = IgrisAccessibilityService.instance?.goHome() ?: false

        @JavascriptInterface
        fun goBack(): Boolean = IgrisAccessibilityService.instance?.goBack() ?: false

        @JavascriptInterface
        fun stopAutopilot() { IgrisAccessibilityService.stopRequested = true }

        @JavascriptInterface
        fun setAlarm(hour: Int, minute: Int, label: String): String {
            return try {
                val i = Intent(android.provider.AlarmClock.ACTION_SET_ALARM).apply {
                    putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                    putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Igris Alarm" })
                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(i)
                val hh = hour.coerceIn(0, 23).toString().padStart(2, '0')
                val mm = minute.coerceIn(0, 59).toString().padStart(2, '0')
                "OK: Alarm $hh:$mm set kar diya!"
            } catch (e: Exception) {
                "ERR: Alarm set nahi hua (${e.message})"
            }
        }

        @JavascriptInterface
        fun setTimer(seconds: Int, label: String): String {
            return try {
                val secs = seconds.coerceAtLeast(1)
                val i = Intent(android.provider.AlarmClock.ACTION_SET_TIMER).apply {
                    putExtra(android.provider.AlarmClock.EXTRA_LENGTH, secs)
                    putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label.ifBlank { "Igris Timer" })
                    putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(i)
                "OK: Timer ${secs}s start kar diya!"
            } catch (e: Exception) {
                "ERR: Timer set nahi hua (${e.message})"
            }
        }

        @JavascriptInterface
        fun openDialer(number: String): String {
            return placeDirectCall(number, number)
        }

        private fun placeDirectCall(number: String, displayLabel: String): String {
            return try {
                val clean = number.replace(Regex("[^0-9+#*]"), "")
                if (clean.isBlank()) return "ERR: Valid phone number nahi mila"
                val hasCallPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.CALL_PHONE
                ) == PackageManager.PERMISSION_GRANTED
                val action = if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL
                val i = Intent(action, android.net.Uri.parse("tel:$clean")).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                act.runOnUiThread {
                    try { ctx.startActivity(i) } catch (_: Exception) {}
                }
                if (hasCallPerm) {
                    "OK: $displayLabel ($clean) ko call laga diya!"
                } else {
                    "OK: Dialer me $displayLabel ($clean) khol diya (direct call ke liye Phone permission Allow karo)."
                }
            } catch (e: Exception) {
                "ERR: Call fail (${e.message})"
            }
        }

        @JavascriptInterface
        fun callContact(contactName: String): String {
            val q = contactName.trim().replace(Regex("[.!?,।]+$"), "").trim()
            if (q.isBlank()) return "ERR: Contact ka naam bolo"
            val hasContactsPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasContactsPerm) {
                act.runOnUiThread {
                    ActivityCompat.requestPermissions(
                        act,
                        arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE),
                        102
                    )
                }
                return "ERR: Contacts & Phone permission Allow dabao aur phir se 'call $q' bolo!"
            }
            // Smart Hindi/English aliases so "mummy" also finds "Mom", "Maa", "Aai", "मम्मी", etc.
            val ql = q.lowercase(Locale.ROOT)
            val searchTerms = when {
                ql in listOf("mummy", "mom", "maa", "mother", "ammi", "aai", "मम्मी", "माँ", "मां", "आई") ->
                    listOf(q, "mummy", "mom", "maa", "mother", "aai", "ammi")
                ql in listOf("papa", "dad", "father", "baba", "abbu", "पापा", "डैड", "बाबा") ->
                    listOf(q, "papa", "dad", "father", "baba", "abbu")
                ql in listOf("bhai", "brother", "bhaiya", "भाई", "भैया") ->
                    listOf(q, "bhai", "brother", "bhaiya")
                else -> listOf(q)
            }.distinct()

            return try {
                val cr = ctx.contentResolver
                val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                val proj = arrayOf(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                for (term in searchTerms) {
                    val sel = "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?"
                    val args = arrayOf("%$term%")
                    cr.query(uri, proj, sel, args, null)?.use { c ->
                        var bestName = ""
                        var bestNum = ""
                        while (c.moveToNext()) {
                            val name = c.getString(0) ?: continue
                            val num = c.getString(1) ?: continue
                            if (name.equals(term, ignoreCase = true)) {
                                return placeDirectCall(num, name)
                            }
                            if (bestNum.isBlank() && Regex("\\b" + Regex.escape(term) + "\\b", RegexOption.IGNORE_CASE).containsMatchIn(name)) {
                bestName = name
                bestNum = num
            }
                        }
                        if (bestNum.isNotBlank()) {
                            return placeDirectCall(bestNum, bestName)
                        }
                    }
                }
                "ERR: '$q' contacts me nahi mila. Exact saved naam ya number bolo!"
            } catch (e: Exception) {
                "ERR: Contact search fail (${e.message})"
            }
        }

        @JavascriptInterface
        fun playYouTube(query: String): String {
            return try {
                val enc = java.net.URLEncoder.encode(query.trim(), "UTF-8")
                val url = "https://www.youtube.com/results?search_query=$enc"
                val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                    setPackage("com.google.android.youtube")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    ctx.startActivity(i)
                } catch (_: Exception) {
                    val fb = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(fb)
                }
                "OK: YouTube par '$query' search kar diya!"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        @JavascriptInterface
        fun searchGoogle(query: String): String {
            return try {
                val enc = java.net.URLEncoder.encode(query.trim(), "UTF-8")
                val url = "https://www.google.com/search?q=$enc"
                val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(i)
                "OK: Google par '$query' search kar diya!"
            } catch (e: Exception) {
                "ERR: ${e.message}"
            }
        }

        private fun resolveContactNumber(nameOrNumber: String): Pair<String, String>? {
            val raw = nameOrNumber.trim().replace(Regex("[.!?,।]+$"), "").trim()
            if (raw.isBlank()) return null
            val digitsOnly = raw.replace(Regex("[^0-9+]"), "")
            if (digitsOnly.length >= 10 && raw.all { it.isDigit() || it in "+- ()" }) {
                return Pair(raw, digitsOnly)
            }
            val hasContactsPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, Manifest.permission.READ_CONTACTS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasContactsPerm) return null
            val ql = raw.lowercase(Locale.ROOT)
            val terms = when {
                ql in listOf("mummy", "mom", "maa", "mother", "ammi", "aai", "मम्मी", "माँ", "मां", "आई") ->
                    listOf(raw, "mummy", "mom", "maa", "mother", "aai", "ammi")
                ql in listOf("papa", "dad", "father", "baba", "abbu", "पापा", "डैड", "बाबा") ->
                    listOf(raw, "papa", "dad", "father", "baba", "abbu")
                ql in listOf("bhai", "brother", "bhaiya", "भाई", "भैया") ->
                    listOf(raw, "bhai", "brother", "bhaiya")
                else -> listOf(raw)
            }.distinct()
            val cr = ctx.contentResolver
            val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
            val proj = arrayOf(
                android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
            )
            for (term in terms) {
                cr.query(uri, proj, "${android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$term%"), null)?.use { c ->
                    var bestName = ""
                    var bestNum = ""
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        val num = c.getString(1) ?: continue
                        if (name.equals(term, ignoreCase = true)) return Pair(name, num)
                        if (bestNum.isBlank()) { bestName = name; bestNum = num }
                    }
                    if (bestNum.isNotBlank()) return Pair(bestName, bestNum)
                }
            }
            return null
        }

        @JavascriptInterface
        fun lookupContactNumber(query: String): String {
            return try {
                val raw = query.trim().replace(Regex("[.!?,।]+$"), "").trim()
                if (raw.isBlank()) {
                    return JSONObject().put("found", false).put("error", "Naam clear nahi tha, phir bolo.").toString()
                }
                val hasPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.READ_CONTACTS
                ) == PackageManager.PERMISSION_GRANTED
                if (!hasPerm) {
                    return JSONObject().put("found", false).put("error", "Contacts permission allow nahi hai — app settings me Contacts ON karo.").toString()
                }
                val nickPrefs = ctx.getSharedPreferences("igris_nicknames", Context.MODE_PRIVATE)
                val rl = raw.lowercase(Locale.ROOT)
                val alias = (nickPrefs.getString(rl, null) ?: nickPrefs.getString(raw, null) ?: "").trim()
                val baseList = listOfNotNull(
                    alias.takeIf { it.isNotBlank() },
                    raw
                )
                val searchTerms = linkedSetOf<String>()
                for (item in baseList) {
                    val il = item.lowercase(Locale.ROOT)
                    searchTerms.add(il)
                    when {
                        il in listOf("mummy", "mom", "maa", "mother", "ammi", "aai", "मम्मी", "माँ", "मां", "आई") ->
                            searchTerms.addAll(listOf("mummy", "mom", "maa", "mother", "aai", "ammi"))
                        il in listOf("papa", "pappa", "dad", "father", "baba", "abbu", "पापा", "पप्पा", "डैड", "बाबा") ->
                            searchTerms.addAll(listOf("papa", "pappa", "dad", "father", "baba", "abbu"))
                        il in listOf("bhai", "brother", "bhaiya", "भाई", "भैया") ->
                            searchTerms.addAll(listOf("bhai", "brother", "bhaiya"))
                    }
                }
                val cr = ctx.contentResolver
                val uri = android.provider.ContactsContract.CommonDataKinds.Phone.CONTENT_URI
                val proj = arrayOf(
                    android.provider.ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    android.provider.ContactsContract.CommonDataKinds.Phone.NUMBER
                )
                var bestScore = 0
                var bestName = ""
                var bestNum = ""
                cr.query(uri, proj, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val dn = (c.getString(0) ?: "").trim()
                        val num = (c.getString(1) ?: "").trim()
                        if (dn.isEmpty() || num.isEmpty()) continue
                        val dl = dn.lowercase(Locale.ROOT)
                        val sc = when {
                            searchTerms.any { dl == it } -> 100
                            searchTerms.any { Regex("\\b" + Regex.escape(it) + "\\b", RegexOption.IGNORE_CASE).containsMatchIn(dl) } -> 80
                            searchTerms.any { dl.contains(it) } -> 50
                            else -> 0
                        }
                        if (sc > bestScore) {
                            bestScore = sc
                            bestName = dn
                            bestNum = num
                            if (bestScore == 100) break
                        }
                    }
                }
                if (bestNum.isNotBlank()) {
                    JSONObject()
                        .put("found", true)
                        .put("name", bestName)
                        .put("number", bestNum)
                        .toString()
                } else {
                    val label = if (alias.isNotBlank()) "$raw ($alias)" else raw
                    JSONObject()
                        .put("found", false)
                        .put("error", "'$label' contacts me nahi mila.")
                        .toString()
                }
            } catch (e: Exception) {
                JSONObject().put("found", false).put("error", "Contact lookup fail: ${e.message ?: "err"}").toString()
            }
        }

        private fun normalizeIndianPhone(num: String): String {
            var d = num.replace(Regex("[^0-9]"), "")
            if (d.length == 10) d = "91$d"
            else if (d.length == 11 && d.startsWith("0")) d = "91${d.substring(1)}"
            return d
        }

        @JavascriptInterface
        fun sendWhatsAppTo(target: String, message: String): String {
            return try {
                val enc = java.net.URLEncoder.encode(message.trim(), "UTF-8")
                val resolved = resolveContactNumber(target)
                if (resolved != null) {
                    val phone = normalizeIndianPhone(resolved.second)
                    val url = "https://api.whatsapp.com/send?phone=$phone&text=$enc"
                    val i = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    act.runOnUiThread {
                        try { ctx.startActivity(i) } catch (_: Exception) {}
                    }
                    "OK: WhatsApp par ${resolved.first} ka chat message ke saath khol diya!"
                } else {
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, message)
                        setPackage("com.whatsapp")
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    act.runOnUiThread {
                        try { ctx.startActivity(i) } catch (_: Exception) {
                            try {
                                ctx.startActivity(Intent.createChooser(i, "Send message").apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                })
                            } catch (_: Exception) {}
                        }
                    }
                    "OK: WhatsApp share open kar diya — '$target' ko select karke Send dabao!"
                }
            } catch (e: Exception) {
                "ERR: WhatsApp message fail (${e.message})"
            }
        }

        @JavascriptInterface
        fun sendSmsTo(target: String, message: String): String {
            return try {
                val resolved = resolveContactNumber(target)
                val phone = resolved?.second?.replace(Regex("[^0-9+]"), "") ?: ""
                val uri = if (phone.isNotBlank()) "smsto:$phone" else "smsto:"
                val i = Intent(Intent.ACTION_SENDTO, android.net.Uri.parse(uri)).apply {
                    putExtra("sms_body", message)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                act.runOnUiThread {
                    try { ctx.startActivity(i) } catch (_: Exception) {}
                }
                if (resolved != null) {
                    "OK: SMS me ${resolved.first} ($phone) aur message ready hai!"
                } else {
                    "OK: SMS app message ke saath khol diya — '$target' choose karo!"
                }
            } catch (e: Exception) {
                "ERR: SMS fail (${e.message})"
            }
        }

        @JavascriptInterface
        fun shareTextToApp(appName: String, message: String): String {
            return try {
                val q = appName.trim().lowercase(Locale.ROOT)
                val pkg = when {
                    q.contains("whatsapp") || q == "wa" -> "com.whatsapp"
                    q.contains("telegram") || q == "tg" -> "org.telegram.messenger"
                    q.contains("insta") -> "com.instagram.android"
                    q.contains("gmail") || q.contains("mail") -> "com.google.android.gm"
                    else -> null
                }
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, message)
                    if (pkg != null) setPackage(pkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                act.runOnUiThread {
                    try {
                        ctx.startActivity(if (pkg != null) i else Intent.createChooser(i, "Share via").apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        })
                    } catch (_: Exception) {
                        try {
                            val fb = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_TEXT, message)
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            ctx.startActivity(Intent.createChooser(fb, "Share message").apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            })
                        } catch (_: Exception) {}
                    }
                }
                "OK: ${appName.ifBlank { "Share" }} me message ready kar diya!"
            } catch (e: Exception) {
                "ERR: Share fail (${e.message})"
            }
        }

        @JavascriptInterface
        fun openWhatsAppSend(text: String): String {
            return try {
                val i = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                    setPackage("com.whatsapp")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                ctx.startActivity(i)
                "OK: WhatsApp share open kar diya — contact choose karo!"
            } catch (e: Exception) {
                "ERR: WhatsApp nahi mila (${e.message})"
            }
        }

        @JavascriptInterface
        fun startScreenOffWake(): String = try {
            val i = Intent(ctx, IgrisWakeService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
            "OK: Screen-off wake ON"
        } catch (e: Exception) { "ERR: ${e.message}" }

        @JavascriptInterface
        fun stopScreenOffWake(): String = try {
            ctx.stopService(Intent(ctx, IgrisWakeService::class.java))
            "OK: Screen-off wake OFF"
        } catch (e: Exception) { "ERR: ${e.message}" }

        @JavascriptInterface
        fun getDeviceTelemetryJson(): String = OpenJarvisCore(ctx).getDeviceTelemetry().toString()

        @JavascriptInterface
        fun getOpenJarvisBrief(): String = OpenJarvisCore(ctx).buildMorningBrief()

        @JavascriptInterface
        fun getBatteryPercent(): Int {
            return try {
                val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as android.os.BatteryManager
                bm.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            } catch (_: Exception) {
                -1
            }
        }

        @JavascriptInterface
        fun syncPendingTasks(count: Int) {
            try {
                ctx.getSharedPreferences("igris_state", Context.MODE_PRIVATE)
                    .edit().putInt("pending_tasks", count.coerceAtLeast(0)).apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun syncTasksSnapshot(tasksJson: String) {
            try {
                ctx.getSharedPreferences("igris_state", Context.MODE_PRIVATE)
                    .edit().putString("tasks_json", tasksJson.take(16000)).apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun pickFileToBeamToPc() {
            act.runOnUiThread {
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                    @Suppress("DEPRECATION")
                    act.startActivityForResult(i, 709)
                } catch (e: Exception) {
                    Toast.makeText(act, "File picker error: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun pushPhoneStatusToPc() {
            IgrisPcBridge.pushPhoneStatusAsync(ctx)
        }

        @JavascriptInterface
        fun syncBrainToPc(tasksJson: String, memoryJson: String) {
            IgrisPcBridge.syncBrainWithPc(ctx, tasksJson, memoryJson) { mergedTasks, mergedMem ->
                act.runOnUiThread {
                    try {
                        val tq = JSONObject.quote(mergedTasks)
                        val mq = JSONObject.quote(mergedMem)
                        act.sendJs("window.onPcBrainSynced && window.onPcBrainSynced($tq, $mq);")
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun setVoiceTtsConfig(engine: String, edgeVoice: String) {
            try {
                IgrisPcBridge.setVoiceEngine(ctx, engine)
                IgrisPcBridge.setEdgeTtsVoice(ctx, edgeVoice)
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun playEdgeTtsViaPcAsync(text: String, voice: String, reqId: String) {
            Thread {
                val (mp3Bytes, info) = try {
                    IgrisPcBridge.fetchEdgeTtsMp3(ctx, text, voice, 2500)
                } catch (e: Exception) {
                    null to (e.message ?: "error")
                }
                if (mp3Bytes != null && mp3Bytes.size > 256) {
                    try {
                        val out = File(act.cacheDir, "edge_tts_play.mp3")
                        out.writeBytes(mp3Bytes)
                        act.runOnUiThread {
                            try {
                                act.edgeTtsPlayer?.let {
                                    if (it.isPlaying) it.stop()
                                    it.release()
                                }
                                act.edgeTtsPlayer = MediaPlayer().apply {
                                    setDataSource(out.absolutePath)
                                    setOnCompletionListener { mp ->
                                        try { mp.release() } catch (_: Exception) {}
                                        if (act.edgeTtsPlayer === mp) act.edgeTtsPlayer = null
                                    }
                                    prepare()
                                    start()
                                }
                                val rid = JSONObject.quote(reqId)
                                val inf = JSONObject.quote(info)
                                act.sendJs("window.onEdgeTtsResult && window.onEdgeTtsResult($rid, true, $inf);")
                            } catch (e: Exception) {
                                val rid = JSONObject.quote(reqId)
                                val inf = JSONObject.quote(e.message ?: "player error")
                                act.sendJs("window.onEdgeTtsResult && window.onEdgeTtsResult($rid, false, $inf);")
                            }
                        }
                        return@Thread
                    } catch (e: Exception) {
                        val rid = JSONObject.quote(reqId)
                        val inf = JSONObject.quote(e.message ?: "cache write error")
                        act.runOnUiThread { act.sendJs("window.onEdgeTtsResult && window.onEdgeTtsResult($rid, false, $inf);") }
                        return@Thread
                    }
                }
                val rid = JSONObject.quote(reqId)
                val inf = JSONObject.quote(info)
                act.runOnUiThread { act.sendJs("window.onEdgeTtsResult && window.onEdgeTtsResult($rid, false, $inf);") }
            }.start()
        }

        @JavascriptInterface
        fun getNotifMirrorPrefs(): String {
            return try {
                IgrisPcBridge.getNotifMirrorPrefsJson(ctx)
            } catch (_: Exception) {
                """{"mirrorWhatsapp":true,"ignoreGroups":true}"""
            }
        }

        @JavascriptInterface
        fun setNotifMirrorPrefs(mirrorWhatsapp: Boolean, ignoreGroups: Boolean) {
            try { IgrisPcBridge.setNotifMirrorPrefs(ctx, mirrorWhatsapp, ignoreGroups) } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun readLastPcMessageAsync(reqId: String) {
            IgrisPcBridge.readLastMirroredMessage(ctx) { reply ->
                act.runOnUiThread {
                    try {
                        val rid = JSONObject.quote(reqId)
                        val rq = JSONObject.quote(reply)
                        act.sendJs("window.onLastPcMessage && window.onLastPcMessage($rid, $rq);")
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun getNicknamesJson(): String {
            return try {
                val sp = ctx.getSharedPreferences("igris_nicknames", Context.MODE_PRIVATE)
                val obj = JSONObject()
                sp.all.forEach { (k, v) ->
                    if (v is String && k.isNotBlank() && v.isNotBlank()) obj.put(k, v)
                }
                obj.toString()
            } catch (_: Exception) { "{}" }
        }

        @JavascriptInterface
        fun restoreNicknamesJson(json: String) {
            try {
                val obj = JSONObject(json)
                val ed = ctx.getSharedPreferences("igris_nicknames", Context.MODE_PRIVATE).edit()
                val it = obj.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = obj.optString(k, "").trim()
                    if (k.isNotBlank() && v.isNotBlank()) ed.putString(k, v)
                }
                ed.apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun getLastBackupInfo(): String {
            return try {
                IgrisPcBridge.getLastBackupInfoJson(ctx)
            } catch (_: Exception) {
                """{"ts":0,"iso":"Never","dueDaily":true}"""
            }
        }

        @JavascriptInterface
        fun backupToPcAsync(payloadJson: String, auto: Boolean) {
            IgrisPcBridge.uploadBackupToPcAsync(ctx, payloadJson, auto) { ok, msg, ts ->
                act.runOnUiThread {
                    try {
                        val mq = JSONObject.quote(msg)
                        act.sendJs("window.onPcBackupResult && window.onPcBackupResult($ok, $mq, $auto, $ts);")
                    } catch (_: Exception) {}
                }
            }
        }

        @JavascriptInterface
        fun restoreFromPcAsync() {
            IgrisPcBridge.fetchBackupFromPcAsync(ctx) { ok, msg, dataJson ->
                act.runOnUiThread {
                    try {
                        val mq = JSONObject.quote(msg)
                        val dq = JSONObject.quote(dataJson)
                        act.sendJs("window.onPcRestoreResult && window.onPcRestoreResult($ok, $mq, $dq);")
                    } catch (_: Exception) {}
                }
            }
        }

    }
}
