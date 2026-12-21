package com.sonuai.offline

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * Sonu AI v2.0 — Hybrid Gemini + Offline Assistant + Gemini Live Voice Call.
 * Features:
 * - Persistent localStorage (API key, Long-Term Memory, chats, and imported JSON packs)
 * - Native Android file picker for "Import JSON Batch"
 * - Native Gemini Live API WebSocket Voice Bridge (RECORD_AUDIO + 16kHz/24kHz PCM)
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private lateinit var liveVoiceEngine: GeminiLiveVoiceEngine

    private var pendingVoiceApiKey: String = ""
    private var pendingVoicePrompt: String = ""
    private var pendingVoiceName: String = "Aoede"

    private val jsonFilePicker = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback != null) {
            callback.onReceiveValue(if (uri != null) arrayOf(uri) else null)
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted: Boolean ->
        if (granted && pendingVoiceApiKey.isNotBlank()) {
            liveVoiceEngine.start(pendingVoiceApiKey, pendingVoicePrompt, pendingVoiceName)
        } else {
            notifyJsStatus("error", "Mic permission chara Live Voice cholbe na!")
        }
    }

    private fun notifyJsStatus(state: String, label: String) {
        val js = "window.onNativeVoiceStatus && window.onNativeVoiceStatus(${JSONObject.quote(state)}, ${JSONObject.quote(label)});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun notifyJsTranscript(isUser: Boolean, text: String) {
        val js = "window.onNativeVoiceTranscript && window.onNativeVoiceTranscript($isUser, ${JSONObject.quote(text)});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    private fun notifyJsLevel(level: Float) {
        val js = "window.onNativeVoiceLevel && window.onNativeVoiceLevel($level);"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    inner class SonuVoiceBridge {
        @JavascriptInterface
        fun isAvailable(): Boolean = true

        @JavascriptInterface
        fun startLiveCall(apiKey: String, systemPrompt: String) {
            startLiveCallWithVoice(apiKey, systemPrompt, "Aoede")
        }

        @JavascriptInterface
        fun startLiveCallWithVoice(apiKey: String, systemPrompt: String, voiceName: String) {
            pendingVoiceApiKey = apiKey
            pendingVoicePrompt = systemPrompt
            pendingVoiceName = voiceName.ifBlank { "Aoede" }
            runOnUiThread {
                val hasMic = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasMic) {
                    liveVoiceEngine.start(apiKey, systemPrompt, pendingVoiceName)
                } else {
                    micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
        }

        @JavascriptInterface
        fun stopLiveCall() {
            runOnUiThread { liveVoiceEngine.stop() }
        }

        @JavascriptInterface
        fun setMuted(muted: Boolean) {
            runOnUiThread { liveVoiceEngine.setMuted(muted) }
        }

        @JavascriptInterface
        fun sendLiveText(text: String) {
            runOnUiThread { liveVoiceEngine.sendText(text) }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#05070D")
        window.navigationBarColor = Color.parseColor("#05070D")

        liveVoiceEngine = GeminiLiveVoiceEngine(
            context = applicationContext,
            onStatus = { state, label -> notifyJsStatus(state, label) },
            onTranscript = { isUser, text -> notifyJsTranscript(isUser, text) },
            onLevel = { lvl -> notifyJsLevel(lvl) }
        )

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#05070D"))
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
            }

            addJavascriptInterface(SonuVoiceBridge(), "SonuVoiceBridge")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        jsonFilePicker.launch(arrayOf("application/json", "text/plain", "*/*"))
                        true
                    } catch (_: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/sonu_ai.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })
    }

    override fun onDestroy() {
        liveVoiceEngine.stop()
        filePathCallback?.onReceiveValue(null)
        webView.destroy()
        super.onDestroy()
    }
}
