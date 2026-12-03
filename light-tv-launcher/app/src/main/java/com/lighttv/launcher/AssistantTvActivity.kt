package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import java.util.Locale

/** TV-side entry point for Асист. Uses the same token-protected assistant service as Safari. */
class AssistantTvActivity : Activity() {
    private lateinit var webView: WebView
    private var voiceRequestPending = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = (
            android.view.View.SYSTEM_UI_FLAG_FULLSCREEN or
            android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        )
        try {
            startForegroundService(Intent(this, RadikControlService::class.java))
        } catch (_: Exception) {
            try { startService(Intent(this, RadikControlService::class.java)) } catch (_: Exception) { }
        }

        webView = WebView(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(16, 24, 32))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?, request: android.webkit.WebResourceRequest?, error: android.webkit.WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        Toast.makeText(this@AssistantTvActivity, "Асист пока недоступен. Проверь запуск Radik Control.", Toast.LENGTH_LONG).show()
                    }
                }
            }
            addJavascriptInterface(VoiceBridge(), "AssistBridge")
        }
        setContentView(webView)
        loadAssistantWhenReady()
    }

    private fun loadAssistantWhenReady(attempt: Int = 0) {
        val token = getSharedPreferences("radik_remote_pairing", MODE_PRIVATE)
            .getString("access_token", null)
        if (!token.isNullOrBlank()) {
            webView.loadUrl("http://127.0.0.1:8766/assistant?k=$token&tv=1")
            return
        }
        if (attempt < 20) {
            webView.postDelayed({ loadAssistantWhenReady(attempt + 1) }, 300L)
        } else {
            Toast.makeText(this, "Не удалось запустить сервис Асиста. Открой Radik и попробуй снова.", Toast.LENGTH_LONG).show()
        }
    }

    private inner class VoiceBridge {
        @JavascriptInterface
        fun startVoiceRecognition() {
            runOnUiThread {
                if (voiceRequestPending) return@runOnUiThread
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ru-RU")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "ru-RU")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Скажите команду для Асиста")
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                }
                try {
                    voiceRequestPending = true
                    startActivityForResult(intent, REQUEST_VOICE)
                } catch (_: Exception) {
                    voiceRequestPending = false
                    webView.evaluateJavascript("window.assistVoiceUnavailable && window.assistVoiceUnavailable()", null)
                    Toast.makeText(this@AssistantTvActivity, "На телевизоре не найден сервис распознавания речи. Используй микрофон iPhone.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    @Deprecated("Legacy activity result used for broad Android TV compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_VOICE) return
        voiceRequestPending = false
        if (resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            val quoted = org.json.JSONObject.quote(spoken)
            webView.evaluateJavascript("window.assistVoiceResult && window.assistVoiceResult($quoted)", null)
        }
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AssistBridge")
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object { private const val REQUEST_VOICE = 7401 }
}
