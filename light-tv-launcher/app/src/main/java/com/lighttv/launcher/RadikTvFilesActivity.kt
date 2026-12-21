package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.MimeTypeMap
import android.view.MotionEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** Local-only TV file UI. No network content or remote navigation is allowed. */
class RadikTvFilesActivity : Activity() {
    private lateinit var web: WebView
    private val worker = Executors.newSingleThreadExecutor()
    private val repo = RadikNativeFileRepository()
    private var alive = true
    private val root = RadikNativeFileRepository.ROOT

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Match the HTML canvas so the launch window never flashes black/white.
        val launchBg = RadikThemeManager.pageBackground(this)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(launchBg))
        window.decorView.setBackgroundColor(launchBg)
        val html = assets.open("files_tv/index.html").bufferedReader().use { it.readText() }
        web = WebView(this)
        web.setBackgroundColor(launchBg)
        web.settings.apply {
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
            domStorageEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
        }
        web.addJavascriptInterface(Bridge(), "FilesTV")
        setContentView(web)
        RadikSystemPointer.apply(this)
        // Inline assets from the APK only; no file:// or network origin.
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private fun safePath(raw: String): String {
        require(raw.length in 1..512 && raw.none { it.isISOControl() })
        val base = File(root).canonicalFile
        val f = File(raw).canonicalFile
        require(f == base || f.path.startsWith(base.path + "/"))
        return f.path
    }

    private fun reply(id: Int, result: JSONObject) {
        runOnUiThread {
            if (alive) web.evaluateJavascript("window.receive(" + id + "," + result.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029") + ")", null)
        }
    }

    inner class Bridge {
        @JavascriptInterface fun request(id: Int, operation: String, raw: String, argument: String) {
            if (!alive) return
            worker.execute {
                val result = try {
                    val path = safePath(raw)
                    when (operation) {
                        "themeGet" -> JSONObject().put("ok", true)
                            .put("theme", RadikThemeManager.current(this@RadikTvFilesActivity).id)
                            .put("colors", RadikThemeManager.customColors(this@RadikTvFilesActivity))
                        "themeSet" -> {
                            val selected = RadikThemeManager.set(this@RadikTvFilesActivity, argument)
                            JSONObject().put("ok", true).put("theme", selected.id)
                        }
                        "list" -> {
                            val items = JSONArray()
                            repo.list(path).forEach {
                                items.put(JSONObject().put("name", it.name).put("path", it.path)
                                    .put("dir", it.isDirectory).put("size", it.sizeOrCount)
                                    .put("modified", it.modifiedAtSeconds))
                            }
                            val stat = StatFs(root)
                            JSONObject().put("ok", true).put("items", items)
                                .put("total", stat.totalBytes).put("free", stat.availableBytes)
                        }
                        "mkdir" -> RadikWebFileManager.createFolder(path, argument)
                        "rename" -> repo.rename(path, argument)
                        "delete" -> repo.delete(path)
                        "copy" -> repo.copyUnique(path, safePath(argument))
                        "move" -> RadikWebFileManager.move(path, safePath(argument))
                        "text" -> JSONObject().put("ok", true).put("text", repo.readText(path))
                        "open" -> {
                            val file = File(path)
                            require(file.isFile)
                            runOnUiThread { if (alive) openExternal(file) }
                            JSONObject().put("ok", true)
                        }
                        "exit" -> {
                            runOnUiThread { finish() }
                            JSONObject().put("ok", true)
                        }
                        else -> JSONObject().put("ok", false).put("message", "Неизвестная операция")
                    }
                } catch (e: Exception) {
                    JSONObject().put("ok", false).put("message", e.message ?: "Нет доступа")
                }
                reply(id, result)
            }
        }
    }

    private fun openExternal(file: File) {
        try {
            val ext = file.extension.lowercase()
            val mime = if (ext == "apk") "application/vnd.android.package-archive"
                else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val uri = RootFileProvider.createUri(this, file)
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(intent, "Открыть файл"))
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Нет приложения для открытия файла", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_MENU || keyCode == android.view.KeyEvent.KEYCODE_INFO) {
            if (event.repeatCount == 0) web.evaluateJavascript("window.menuSelected && window.menuSelected()", null)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::web.isInitialized && RadikWebViewMouseBridge.dispatch(web, event)) return true
        return super.dispatchTouchEvent(event)
    }

    @Deprecated("Handled by TV UI")
    override fun onBackPressed() {
        web.evaluateJavascript("window.back && window.back()", null)
    }

    override fun onDestroy() {
        alive = false
        worker.shutdownNow()
        web.removeJavascriptInterface("FilesTV")
        web.destroy()
        super.onDestroy()
    }
}