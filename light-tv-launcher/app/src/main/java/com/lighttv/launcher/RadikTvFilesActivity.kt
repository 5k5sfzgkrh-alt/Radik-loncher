package com.lighttv.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView

/**
 * TV view of the same Gemini file portal used by Safari.
 * The local web server and RadikWebFileManager remain the single source of truth.
 */
class RadikTvFilesActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private var pageLoaded = false

    private val waitForServer = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (RadikControlService.serverReady && RadikControlService.serverUrl.isNotBlank()) {
                loadPortal()
            } else {
                status.text = "Подключаю файловый портал…"
                handler.postDelayed(this, 250L)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.loadsImagesAutomatically = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    pageLoaded = true
                    status.visibility = View.GONE
                    // Widen the existing Gemini portal for TV viewing without creating
                    // a second file-manager UI or changing the Safari presentation.
                    view?.evaluateJavascript(
                        "(function(){var s=document.createElement('style');s.textContent=" +
                            "'body{max-width:1440px!important;width:100%!important;padding:28px!important;font-size:19px!important}' +" +
                            "'#files-panel{display:block!important}#remote-panel,#apps-panel,#terminal-panel,.tabs{display:none!important}' +" +
                            "'#files-panel .manage-card{padding:22px!important}#files-panel button{min-height:56px!important;font-size:17px!important;padding:12px 18px!important}' +" +
                            "'#files-list .manage-row{min-height:68px!important;padding:16px!important;font-size:18px!important}' +" +
                            "'#files-panel input{min-height:54px!important;font-size:17px!important}';document.head.appendChild(s);" +
                            "var first=document.querySelector('#files-list .manage-row, #files-go, #files-up');if(first)first.focus();" +
                            "setTimeout(function(){var row=document.querySelector('#files-list .manage-row');if(row)row.focus();},900);" +
                            "})();",
                        null
                    )
                }

                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                    if (request?.isForMainFrame == true) {
                        status.visibility = View.VISIBLE
                        status.text = "Не удалось открыть проводник. Проверь подключение сервера."
                    }
                }
            }
        }
        root.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        status = TextView(this).apply {
            text = "Запускаю проводник Gemini…"
            setTextColor(Color.WHITE)
            textSize = 20f
            gravity = Gravity.CENTER
            setBackgroundColor(0xDD080D18.toInt())
        }
        root.addView(status, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(root)

        val serviceIntent = Intent(this, RadikControlService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
        else startService(serviceIntent)
        handler.post(waitForServer)
    }

    private fun loadPortal() {
        if (pageLoaded || isFinishing || isDestroyed) return
        val remote = Uri.parse(RadikControlService.serverUrl)
        val local = remote.buildUpon()
            .encodedAuthority("localhost:${remote.port}")
            .appendQueryParameter("tab", "files")
            .appendQueryParameter("tv", "1")
            .build()
            .toString()
        webView.loadUrl(local)
        webView.requestFocus()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        handler.removeCallbacks(waitForServer)
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }
}
