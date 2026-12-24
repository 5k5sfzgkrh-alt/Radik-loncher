package com.lighttv.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.JavascriptInterface
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import java.net.URLEncoder

/** Gemini-provided Luna-style browser UI, integrated as Radik's built-in browser. */
class RadikBrowserActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var topHud: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var progressBar: ProgressBar
    private lateinit var btnUa: Button
    private lateinit var btnSearch: Button
    private lateinit var browserCursor: RadikBrowserCursorView
    private var cursorKindScriptInstalled = false
    private var lastCursorClassifyAt = 0L
    private var lastCursorClassifyX = Float.NaN
    private var lastCursorClassifyY = Float.NaN

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var uaModeIndex = 0
    private var defaultUserAgent = ""
    private var searchEngineIndex = 0
    private val searchEngines = listOf("ЯНДЕКС" to "https://yandex.ru/search/?text=", "GOOGLE" to "https://www.google.com/search?q=")

    private val uaModes = listOf(
        "TV" to null,
        "DESK" to "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
        "MOB" to "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
    )
    private val hudHandler = Handler(Looper.getMainLooper())
    private val hideHudRunnable = Runnable {
        if (customView == null && !urlInput.hasFocus()) {
            topHud.animate().alpha(0f).setDuration(180).withEndAction {
                topHud.visibility = View.GONE
            }.start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF090B10.toInt()
        window.navigationBarColor = 0xFF090B10.toInt()
        setContentView(R.layout.activity_luna_browser)

        webView = findViewById(R.id.webView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        topHud = findViewById(R.id.topHud)
        urlInput = findViewById(R.id.urlInput)
        progressBar = findViewById(R.id.progressBar)
        btnUa = findViewById(R.id.btnUa)
        btnSearch = findViewById(R.id.btnSearch)
        btnSearch.text = searchEngines[searchEngineIndex].first

        defaultUserAgent = webView.settings.userAgentString
        setupWebView()
        setupControls()
        RadikSystemPointer.apply(this)
        installBrowserCursor()

        val initialUrl = intent.getStringExtra(EXTRA_URL) ?: "https://yandex.ru/"
        loadInput(initialUrl)
        scheduleHudHide()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
        }

        webView.addJavascriptInterface(BrowserCursorBridge(), "RadikCursor")
        webView.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER,
                android.view.MotionEvent.ACTION_HOVER_MOVE,
                android.view.MotionEvent.ACTION_MOVE,
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_UP -> updateBrowserCursor(event.rawX, event.rawY)
                android.view.MotionEvent.ACTION_HOVER_EXIT -> browserCursor.hideCursor()
            }
            false
        }
        webView.setOnTouchListener { _, event ->
            if (event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_MOVE,
                    android.view.MotionEvent.ACTION_DOWN,
                    android.view.MotionEvent.ACTION_UP -> updateBrowserCursor(event.rawX, event.rawY)
                }
            }
            false
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                if (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                } catch (_: Exception) {
                    Toast.makeText(this@RadikBrowserActivity, "Ссылка не поддерживается", Toast.LENGTH_SHORT).show()
                }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                cursorKindScriptInstalled = false
                lastCursorClassifyX = Float.NaN
                lastCursorClassifyY = Float.NaN
                url?.let { urlInput.setText(it) }
                progressBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progressBar.visibility = View.GONE
                injectVideoCleanups()
                injectCursorHitTesting()
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progressBar.progress = newProgress
                if (newProgress >= 100) progressBar.visibility = View.GONE
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                val fullView = view ?: return
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = fullView
                customViewCallback = callback
                fullscreenContainer.removeAllViews()
                fullscreenContainer.addView(fullView, ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
                ))
                RadikSystemPointer.apply(fullView, this@RadikBrowserActivity)
                hideNativePointer(fullView)
                fullView.setOnHoverListener { _, event ->
                    when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_HOVER_ENTER,
                        android.view.MotionEvent.ACTION_HOVER_MOVE,
                        android.view.MotionEvent.ACTION_MOVE,
                        android.view.MotionEvent.ACTION_DOWN,
                        android.view.MotionEvent.ACTION_UP -> updateBrowserCursor(event.rawX, event.rawY)
                        android.view.MotionEvent.ACTION_HOVER_EXIT -> browserCursor.hideCursor()
                    }
                    false
                }
                fullView.setOnTouchListener { _, event ->
                    if (event.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
                        updateBrowserCursor(event.rawX, event.rawY)
                    }
                    false
                }
                fullscreenContainer.visibility = View.VISIBLE
                webView.visibility = View.GONE
                topHud.visibility = View.GONE
                progressBar.visibility = View.GONE
            }

            override fun onHideCustomView() {
                hideCustomView()
            }

            override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(this@RadikBrowserActivity)
                popup.settings.javaScriptEnabled = true
                popup.settings.domStorageEnabled = true
                popup.settings.userAgentString = webView.settings.userAgentString
                popup.webViewClient = object : WebViewClient() {
                    private var forwarded = false
                    private fun forward(url: String?) {
                        if (forwarded || url.isNullOrBlank() || url == "about:blank") return
                        forwarded = true
                        webView.loadUrl(url)
                        popup.post { popup.stopLoading(); popup.destroy() }
                    }
                    override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                        forward(request?.url?.toString())
                        return true
                    }
                    override fun onPageStarted(v: WebView?, url: String?, favicon: Bitmap?) { forward(url) }
                }
                popup.webChromeClient = object : WebChromeClient() {
                    override fun onCloseWindow(window: WebView?) {
                        try { window?.stopLoading(); window?.destroy() } catch (_: Exception) { }
                    }
                }
                transport.webView = popup
                resultMsg?.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                // Web pages cannot silently obtain camera/microphone permissions.
                request?.deny()
            }
        }

        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            try {
                val fileName = android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
                val request = DownloadManager.Request(Uri.parse(url))
                    .setMimeType(mimeType)
                    .addRequestHeader("User-Agent", userAgent)
                    .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url).orEmpty())
                    .setTitle(fileName)
                    .setDescription("Загрузка через Radik Browser")
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                Toast.makeText(this, "Загрузка добавлена", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Не удалось начать загрузку", Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun setupControls() {
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener {
            if (webView.canGoBack()) webView.goBack() else finish()
            scheduleHudHide()
        }
        findViewById<ImageButton>(R.id.btnForward).setOnClickListener {
            if (webView.canGoForward()) webView.goForward()
            scheduleHudHide()
        }
        findViewById<ImageButton>(R.id.btnReload).setOnClickListener {
            webView.reload()
            scheduleHudHide()
        }
        btnSearch.setOnClickListener {
            searchEngineIndex = (searchEngineIndex + 1) % searchEngines.size
            btnSearch.text = searchEngines[searchEngineIndex].first
            if (urlInput.hasFocus()) urlInput.clearFocus()
            scheduleHudHide()
        }
        btnUa.setOnClickListener {
            uaModeIndex = (uaModeIndex + 1) % uaModes.size
            val (label, customUa) = uaModes[uaModeIndex]
            btnUa.text = label
            webView.settings.userAgentString = customUa ?: defaultUserAgent
            webView.reload()
            scheduleHudHide()
        }
        urlInput.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                loadInput(urlInput.text.toString())
                webView.requestFocus()
                scheduleHudHide()
                true
            } else false
        }
    }

    private fun loadInput(raw: String) {
        val value = raw.trim()
        if (value.isEmpty()) return
        val target = when {
            value.startsWith("http://", true) || value.startsWith("https://", true) -> value
            value.contains('.') && !value.contains(' ') -> "https://$value"
            else -> "${searchEngines[searchEngineIndex].second}${URLEncoder.encode(value, "UTF-8")}"
        }
        webView.loadUrl(target)
    }

    private inner class BrowserCursorBridge {
        @JavascriptInterface
        fun setKind(kind: String?) { runOnUiThread { browserCursor.setKind(kind) } }
    }

    private fun installBrowserCursor() {
        val root = window.decorView as ViewGroup
        browserCursor = RadikBrowserCursorView(this)
        root.addView(browserCursor, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        browserCursor.pointerIcon = android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)
        webView.pointerIcon = android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)
        // The overlay is the topmost hover target. Classify the page element directly
        // from its coordinates instead of waiting for WebView hover delivery.
        browserCursor.setOnHoverListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_HOVER_ENTER,
                android.view.MotionEvent.ACTION_HOVER_MOVE,
                android.view.MotionEvent.ACTION_MOVE,
                android.view.MotionEvent.ACTION_DOWN,
                android.view.MotionEvent.ACTION_UP -> updateBrowserCursor(event.rawX, event.rawY)
                android.view.MotionEvent.ACTION_HOVER_EXIT -> browserCursor.hideCursor()
            }
            false
        }
    }

    private fun hideNativePointer(view: View) {
        view.pointerIcon = android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_NULL)
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) hideNativePointer(view.getChildAt(index))
        }
    }

    private fun updateBrowserCursor(rawX: Float, rawY: Float) {
        if (!::browserCursor.isInitialized) return
        val rootLocation = IntArray(2)
        window.decorView.getLocationOnScreen(rootLocation)
        browserCursor.moveTo(rawX, rawY, rootLocation[0], rootLocation[1])

        // Convert screen coordinates into normalized WebView viewport coordinates.
        // This remains correct with density scaling, page zoom and different TV resolutions.
        if (customView == null && webView.visibility == View.VISIBLE &&
            rawX >= 0f && rawY >= 0f) {
            val webLocation = IntArray(2)
            webView.getLocationOnScreen(webLocation)
            val localX = rawX - webLocation[0]
            val localY = rawY - webLocation[1]
            if (localX >= 0f && localY >= 0f &&
                localX <= webView.width && localY <= webView.height &&
                webView.width > 0 && webView.height > 0) {
                val now = android.os.SystemClock.uptimeMillis()
                if (now - lastCursorClassifyAt >= 120L &&
                    (kotlin.math.abs(localX - lastCursorClassifyX) >= 4f ||
                     kotlin.math.abs(localY - lastCursorClassifyY) >= 4f ||
                     lastCursorClassifyX.isNaN())) {
                    lastCursorClassifyAt = now
                    lastCursorClassifyX = localX
                    lastCursorClassifyY = localY
                    val nx = (localX / webView.width.toFloat()).coerceIn(0f, 1f)
                    val ny = (localY / webView.height.toFloat()).coerceIn(0f, 1f)
                    webView.evaluateJavascript(
                        "window.__radikClassifyAt && window.__radikClassifyAt($nx,$ny);",
                        null
                    )
                }
            } else {
                browserCursor.setKind("arrow")
            }
        }
    }

    private fun injectCursorHitTesting() {
        if (cursorKindScriptInstalled) return
        cursorKindScriptInstalled = true
        val script = """
            (() => {
              if (window.__radikCursorInstalled) return;
              window.__radikCursorInstalled = true;
              let last = '';
              const classify = (clientX, clientY) => {
                const el = document.elementFromPoint(clientX, clientY);
                if (!el) return;
                const tag = (el.tagName || '').toLowerCase();
                const css = getComputedStyle(el).cursor;
                const editable = el.isContentEditable || tag === 'textarea' ||
                  (tag === 'input' && !['button','checkbox','radio','submit','reset','file','range','color'].includes((el.type || '').toLowerCase()));
                const interactive = !!el.closest('a,button,select,[role="button"],[onclick],input[type="button"],input[type="submit"],summary') ||
                  css === 'pointer' || css === 'grab';
                const kind = editable || css === 'text' ? 'text' : (interactive ? 'hand' : 'arrow');
                if (kind !== last) { last = kind; window.RadikCursor?.setKind(kind); }
              };
              window.__radikClassifyAt = (nx, ny) => {
                const x = Math.max(0, Math.min(window.innerWidth - 1, nx * window.innerWidth));
                const y = Math.max(0, Math.min(window.innerHeight - 1, ny * window.innerHeight));
                classify(x, y);
              };
              // Hit-testing is driven by the throttled native TV pointer bridge.
              // Avoid duplicate pointermove + mousemove listeners on low-memory devices.
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
    }

    private fun injectVideoCleanups() {
        val js = """
            (function() {
              const v = document.querySelector('video');
              if (v) { v.playsInline = true; }
              document.querySelectorAll('[id*="cookie" i],[class*="cookie" i],[id*="consent" i]')
                .forEach(el => { if (el.offsetHeight < 300) el.style.display = 'none'; });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun showHudTemporarily() {
        if (customView != null) return
        hudHandler.removeCallbacks(hideHudRunnable)
        topHud.animate().cancel()
        topHud.alpha = 1f
        topHud.visibility = View.VISIBLE
        scheduleHudHide()
    }

    private fun scheduleHudHide() {
        hudHandler.removeCallbacks(hideHudRunnable)
        hudHandler.postDelayed(hideHudRunnable, 4500L)
    }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean {
        if (::webView.isInitialized && customView == null &&
            RadikWebViewMouseBridge.dispatch(webView, event)) {
            updateBrowserCursor(event.rawX, event.rawY)
            return true
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO -> {
                    showHudTemporarily()
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                    webView.evaluateJavascript(
                        "document.querySelector('video')?.paused ? document.querySelector('video')?.play() : document.querySelector('video')?.pause();",
                        null
                    )
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
            return
        }
        if (topHud.visibility == View.VISIBLE && !webView.hasFocus()) {
            webView.requestFocus()
            hideHudRunnable.run()
            return
        }
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    private fun hideCustomView() {
        fullscreenContainer.removeAllViews()
        fullscreenContainer.visibility = View.GONE
        webView.visibility = View.VISIBLE
        customViewCallback?.onCustomViewHidden()
        customView = null
        customViewCallback = null
        scheduleHudHide()
    }

    override fun onPause() {
        super.onPause()
        if (::webView.isInitialized) {
            webView.onPause()
            webView.pauseTimers()
        }
    }

    override fun onResume() {
        super.onResume()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    override fun onDestroy() {
        hudHandler.removeCallbacksAndMessages(null)
        if (::fullscreenContainer.isInitialized) fullscreenContainer.removeAllViews()
        if (::browserCursor.isInitialized) (browserCursor.parent as? ViewGroup)?.removeView(browserCursor)
        if (::webView.isInitialized) {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.webChromeClient = null
            // WebViewClient is non-null in this Kotlin API; it is released with the WebView.
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "radik_browser_url"
    }
}
