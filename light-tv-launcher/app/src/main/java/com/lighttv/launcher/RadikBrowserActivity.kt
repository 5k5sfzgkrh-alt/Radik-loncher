package com.lighttv.launcher

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import java.net.URLEncoder

/**
 * Lightweight, single-WebView browser for Radik TV.
 * Uses Android System WebView; no Saruki GPL source is copied into this project.
 */
class RadikBrowserActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var pageTitle: TextView
    private lateinit var progress: ProgressBar
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var savedSystemUiVisibility: Int = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF0E1015.toInt()
        window.navigationBarColor = 0xFF0E1015.toInt()
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E1015.toInt())
            setPadding(12, 8, 12, 8)
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        fun navButton(label: String, action: () -> Unit): Button =
            Button(this).apply {
                text = label
                isAllCaps = false
                minWidth = 48
                setTextColor(0xFFFFFFFF.toInt())
                setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF202A3A.toInt()))
                setOnClickListener { action() }
            }
        header.addView(navButton("‹") { if (web.canGoBack()) web.goBack() })
        header.addView(navButton("›") { if (web.canGoForward()) web.goForward() })
        header.addView(navButton("↻") { web.reload() })
        address = EditText(this).apply {
            setSingleLine(true)
            textSize = 16f
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFF9EA4B0.toInt())
            hint = "Введите адрес или поисковый запрос"
            setPadding(14, 0, 14, 0)
            imeOptions = EditorInfo.IME_ACTION_GO
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            setBackgroundColor(0xFF1B2230.toInt())
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    navigate(address.text.toString())
                    true
                } else false
            }
        }
        header.addView(address, LinearLayout.LayoutParams(0, 52, 1f))
        header.addView(navButton("Перейти") { navigate(address.text.toString()) })
        header.addView(navButton("⌂") { web.loadUrl("https://duckduckgo.com/") })
        root.addView(header)

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF0A84FF.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF202A3A.toInt())
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, 3))
        pageTitle = TextView(this).apply {
            text = "Radik Browser"
            textSize = 12f
            setTextColor(0xFF9EA4B0.toInt())
            setPadding(8, 4, 8, 6)
            maxLines = 1
        }
        root.addView(pageTitle)

        web = WebView(this).apply {
            setBackgroundColor(0xFF0E1015.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.loadsImagesAutomatically = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.setSupportZoom(true)
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.javaScriptCanOpenWindowsAutomatically = false
            settings.setSupportMultipleWindows(false)
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val uri = request?.url ?: return false
                    return if (uri.scheme == "http" || uri.scheme == "https") false else {
                        try { startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, uri)) } catch (_: Exception) { }
                        true
                    }
                }
                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    address.setText(url.orEmpty())
                    pageTitle.text = "Загрузка…"
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null) address.setText(url)
                    pageTitle.text = view?.title?.take(160) ?: "Страница загружена"
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    this@RadikBrowserActivity.progress.progress = newProgress
                    this@RadikBrowserActivity.progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
                }
                override fun onReceivedTitle(view: WebView?, title: String?) {
                    pageTitle.text = title?.take(160) ?: "Radik Browser"
                }
                override fun onShowCustomView(view: View?, callback: WebChromeClient.CustomViewCallback?) {
                    val fullView = view ?: return
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = fullView
                    customViewCallback = callback
                    savedSystemUiVisibility = window.decorView.systemUiVisibility
                    web.visibility = View.GONE
                    RadikSystemPointer.apply(fullView, this@RadikBrowserActivity)
                    (window.decorView as? android.widget.FrameLayout)?.addView(
                        fullView,
                        android.widget.FrameLayout.LayoutParams(
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                            android.view.ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    @Suppress("DEPRECATION")
                    window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                }
                override fun onHideCustomView() {
                    hideCustomView()
                }
            }
            setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                try {
                    val request = DownloadManager.Request(Uri.parse(url))
                        .setMimeType(mimeType)
                        .addRequestHeader("User-Agent", userAgent)
                        .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url).orEmpty())
                        .setTitle(android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType))
                        .setDescription("Загрузка через Radik Browser")
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                            android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType))
                    (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
                    Toast.makeText(this@RadikBrowserActivity, "Загрузка добавлена", Toast.LENGTH_SHORT).show()
                } catch (_: Exception) {
                    Toast.makeText(this@RadikBrowserActivity, "Не удалось начать загрузку", Toast.LENGTH_SHORT).show()
                }
            })
        }
        root.addView(web, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        RadikSystemPointer.apply(this)
        val start = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (start.isNotBlank()) navigate(start) else web.loadUrl("https://duckduckgo.com/")
        address.setOnFocusChangeListener { view, focused -> if (focused) address.selectAll() }
    }

    private fun navigate(raw: String) {
        val value = raw.trim()
        if (value.isEmpty()) return
        val url = when {
            value.matches(Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://.*")) -> value
            value.contains('.') && !value.contains(' ') -> "https://$value"
            else -> "https://duckduckgo.com/?q=" + URLEncoder.encode(value, "UTF-8")
        }
        web.loadUrl(url)
        web.requestFocus()
    }

    override fun onBackPressed() {
        if (customView != null) hideCustomView()
        else if (::web.isInitialized && web.canGoBack()) web.goBack()
        else super.onBackPressed()
    }

    private fun hideCustomView() {
        val current = customView ?: return
        (window.decorView as? android.widget.FrameLayout)?.removeView(current)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        if (::web.isInitialized) web.visibility = View.VISIBLE
        window.decorView.systemUiVisibility = savedSystemUiVisibility
    }

    override fun onPause() {
        if (::web.isInitialized) web.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::web.isInitialized) web.onResume()
    }

    override fun onDestroy() {
        if (customView != null) hideCustomView()
        if (::web.isInitialized) {
            web.stopLoading()
            web.loadUrl("about:blank")
            web.clearHistory()
            web.removeAllViews()
            web.destroy()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "radik_browser_url"
    }
}
