package com.igris.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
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

    private lateinit var webView: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var speechRecognizer: SpeechRecognizer? = null
    private var sfxPlayer: MediaPlayer? = null
    private var introPlayer: MediaPlayer? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestIgrisPermissions()
        tts = TextToSpeech(this, this)
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(IgrisBridge(this@MainActivity), "IgrisNative")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            ttsReady = true
            tts?.language = Locale("en", "IN")
            tts?.setPitch(0.92f)
            tts?.setSpeechRate(0.96f)
        }
    }

    fun speakNative(text: String, lang: String, pitch: Float, rate: Float) {
        if (!ttsReady) return
        val locale = when {
            text.any { it in '\u0900'..'\u097F' } || lang.startsWith("hi") -> Locale("hi", "IN")
            lang.startsWith("en-US") -> Locale.US
            else -> Locale("en", "IN")
        }
        tts?.language = locale
        tts?.setPitch(pitch.coerceIn(0.6f, 1.5f))
        tts?.setSpeechRate(rate.coerceIn(0.6f, 1.4f))
        tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "igris_utt")
    }

    fun stopNativeSpeech() {
        tts?.stop()
    }

    fun playAssetAudioNative(fileName: String, volume: Float, isIntro: Boolean): Boolean {
        return try {
            val safeName = fileName.substringAfterLast("/")
            val afd = assets.openFd("audio/$safeName")
            val vol = volume.coerceIn(0.15f, 1.0f)
            runOnUiThread {
                try {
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
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build()
                            )
                            setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                            setVolume(vol, vol)
                            setOnCompletionListener {
                                it.release()
                                if (introPlayer === it) introPlayer = null
                            }
                            prepare()
                            start()
                        }
                    } else {
                        sfxPlayer?.release()
                        sfxPlayer = MediaPlayer().apply {
                            setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build()
                            )
                            setDataSource(afd.fileDescriptor, afd.startOffset, afd.length)
                            setVolume(vol, vol)
                            setOnCompletionListener {
                                it.release()
                                if (sfxPlayer === it) sfxPlayer = null
                            }
                            prepare()
                            start()
                        }
                    }
                    afd.close()
                } catch (_: Exception) {
                    try { afd.close() } catch (_: Exception) {}
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    fun stopAllNativeAudio() {
        runOnUiThread {
            try { introPlayer?.stop(); introPlayer?.release() } catch (_: Exception) {}
            introPlayer = null
            try { sfxPlayer?.stop(); sfxPlayer?.release() } catch (_: Exception) {}
            sfxPlayer = null
        }
    }

    fun startNativeListening(lang: String) {
        runOnUiThread {
            if (!SpeechRecognizer.isRecognitionAvailable(this)) {
                sendJs("window.onNativeVoiceError && window.onNativeVoiceError('SpeechRecognizer unavailable');")
                return@runOnUiThread
            }
            speechRecognizer?.destroy()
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
                        sendJs("window.onNativeVoiceError && window.onNativeVoiceError('code:$error');")
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val best = matches?.firstOrNull() ?: ""
                        val safe = JSONObject.quote(best)
                        sendJs("window.onNativeVoiceResult && window.onNativeVoiceResult($safe);")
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
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1800L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1200L)
            }
            speechRecognizer?.startListening(intent)
        }
    }

    private fun sendJs(js: String) {
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun requestIgrisPermissions() {
        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            needed.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        speechRecognizer?.destroy()
        try { introPlayer?.release() } catch (_: Exception) {}
        try { sfxPlayer?.release() } catch (_: Exception) {}
        tts?.shutdown()
    }

    class IgrisBridge(private val act: MainActivity) {
        private val ctx: Context get() = act

        @JavascriptInterface
        fun speakHuman(text: String, lang: String, pitch: Float, rate: Float) {
            act.speakNative(text, lang, pitch, rate)
        }

        @JavascriptInterface
        fun stopSpeaking() { act.stopNativeSpeech() }

        @JavascriptInterface
        fun playAssetAudio(fileName: String, volume: Float, isIntro: Boolean): Boolean {
            return act.playAssetAudioNative(fileName, volume, isIntro)
        }

        @JavascriptInterface
        fun stopAllAudio() { act.stopAllNativeAudio() }

        @JavascriptInterface
        fun startNativeVoice(lang: String) { act.startNativeListening(lang) }

        @JavascriptInterface
        fun isAccessibilityEnabled(): Boolean = IgrisAccessibilityService.instance != null

        @JavascriptInterface
        fun openAccessibilitySettings() {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }

        @JavascriptInterface
        fun setTorch(on: Boolean): String {
            return try {
                val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
                val camId = cm.cameraIdList.firstOrNull() ?: return "ERR: no camera"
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
        fun tapText(label: String): Boolean {
            val svc = IgrisAccessibilityService.instance ?: return false
            IgrisAccessibilityService.stopRequested = false
            return svc.clickByText(label)
        }

        @JavascriptInterface
        fun goHome(): Boolean = IgrisAccessibilityService.instance?.goHome() ?: false

        @JavascriptInterface
        fun goBack(): Boolean = IgrisAccessibilityService.instance?.goBack() ?: false

        @JavascriptInterface
        fun stopAutopilot() { IgrisAccessibilityService.stopRequested = true }
    }
}
