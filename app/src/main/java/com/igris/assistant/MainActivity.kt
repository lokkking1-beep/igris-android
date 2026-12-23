package com.igris.assistant

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.telecom.TelecomManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestIgrisPermissions()
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
            addJavascriptInterface(IgrisBridge(this@MainActivity), "IgrisNative")
            loadUrl("file:///android_asset/index.html")
        }
        setContentView(webView)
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

    class IgrisBridge(private val ctx: Context) {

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
            // 1) Primary: Official Android TelecomManager API (Android 8.0+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val granted = ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.ANSWER_PHONE_CALLS
                ) == PackageManager.PERMISSION_GRANTED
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
                val granted = ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.ANSWER_PHONE_CALLS
                ) == PackageManager.PERMISSION_GRANTED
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
            val svc = IgrisAccessibilityService.instance
                ?: return "ERR: $reason (Accessibility bhi OFF hai)"
            val ok = svc.clickByText("Answer") || svc.clickByText("Accept")
            return if (ok) "OK: Call answered via Accessibility tap" else "ERR: Answer button nahi mila ($reason)"
        }

        private fun fallbackRejectByAccessibility(reason: String): String {
            val svc = IgrisAccessibilityService.instance
                ?: return "ERR: $reason (Accessibility bhi OFF hai)"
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
        fun stopAutopilot() {
            IgrisAccessibilityService.stopRequested = true
        }
    }
}
