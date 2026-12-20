package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import android.app.ActivityManager
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import android.webkit.*
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Local TV settings. Only allowlisted operations can cross the bridge. */
class RadikSettingsActivity : Activity() {
    private lateinit var web: WebView
    private val worker = Executors.newSingleThreadExecutor()
    private var alive = true
    private val protectedApps = setOf("com.v2ray.ang", "com.radik.ios.tv", packageName)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawableResource(android.R.color.black)
        web = WebView(this)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkLoads = true
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
            override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
        }
        web.addJavascriptInterface(Bridge(), "TV")
        setContentView(web)
        web.loadDataWithBaseURL(null, assets.open("settings_tv/index.html").bufferedReader().use { it.readText() }, "text/html", "UTF-8", null)
    }
    private fun shell(command: String): String {
        val p = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        if (!p.waitFor(8, TimeUnit.SECONDS)) { p.destroy(); error("Тайм-аут") }
        val out = p.inputStream.bufferedReader().use { it.readText().take(16384) }
        check(p.exitValue() == 0) { out.ifBlank { "Команда отклонена" } }
        return out.trim()
    }
    private fun pkg(s: String): String {
        require(s.matches(Regex("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+")))
        return s
    }
    inner class Bridge {
        @JavascriptInterface fun request(id: Int, op: String, value: String) {
            if (!alive) return
            worker.execute {
                val result = try {
                    val o = JSONObject().put("ok", true)
                    when (op) {
                        "info" -> {
                            val m = ActivityManager.MemoryInfo()
                            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(m)
                            val st = StatFs(filesDir.path)
                            o.put("ramTotal", m.totalMem / 1048576).put("ramUsed", (m.totalMem-m.availMem)/1048576)
                            o.put("diskTotal", st.totalBytes).put("diskUsed", st.totalBytes-st.availableBytes)
                            o.put("root", try { shell("id -u") == "0" } catch (_: Exception) { false })
                            o.put("adb", Settings.Global.getString(contentResolver,"adb_enabled") == "1")
                            o.put("ip", shell("ip route get 1.1.1.1 2>/dev/null | head -n 1"))
                            o.put("fingerprint", android.os.Build.FINGERPRINT)
                            o.put("kernel", System.getProperty("os.version"))
                            o.put("apps", org.json.JSONArray(packageManager.getInstalledApplications(0).filter { packageManager.getLaunchIntentForPackage(it.packageName) != null }.map { JSONObject().put("pkg",it.packageName).put("name",packageManager.getApplicationLabel(it).toString()) }))
                        }
                        "volume" -> {
                            val a = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            val n = value.toInt().coerceIn(0,100)
                            a.setStreamVolume(AudioManager.STREAM_MUSIC, n*a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)/100, 0)
                        }
                        "volumeGet" -> {
                            val a = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            o.put("value", a.getStreamVolume(AudioManager.STREAM_MUSIC)*100/a.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                        }
                        "global" -> {
                            val v = JSONObject(value); val k = v.getString("key"); val n = v.getString("value")
                            require(k in setOf("window_animation_scale","transition_animation_scale","animator_duration_scale","auto_time","auto_time_zone","http_proxy","always_finish_activities","adb_wifi_enabled","wifi_on"))
                            require(n.matches(Regex("[a-zA-Z0-9.:_/-]{1,128}")))
                            shell("settings put global $k '$n'")
                        }
                        "process" -> {
                            require(value in setOf("standard","none","one"))
                            val n = when(value) { "none" -> "0"; "one" -> "1"; else -> "-1" }
                            shell("settings put global activity_manager_constants 'max_cached_processes=$n'")
                        }
                        "openApp" -> {
                            val i = packageManager.getLaunchIntentForPackage(pkg(value)) ?: error("Нет приложения")
                            runOnUiThread { startActivity(i) }
                        }
                        "stopApp" -> { val p = pkg(value); require(p !in protectedApps); shell("am force-stop $p") }
                        "cacheApp" -> { val p = pkg(value); require(p !in protectedApps); shell("pm clear --cache-only $p") }
                        "kill" -> shell("am kill-all")
                        "reboot" -> shell("reboot")
                        "recovery" -> shell("reboot recovery")
                        "system" -> {
                            val action = when(value) {
                                "wifi" -> Settings.ACTION_WIFI_SETTINGS
                                "ethernet" -> "android.settings.ETHERNET_SETTINGS"
                                "display" -> Settings.ACTION_DISPLAY_SETTINGS
                                "sound" -> Settings.ACTION_SOUND_SETTINGS
                                "apps" -> Settings.ACTION_APPLICATION_SETTINGS
                                "language" -> Settings.ACTION_LOCALE_SETTINGS
                                "date" -> Settings.ACTION_DATE_SETTINGS
                                "tts" -> "com.android.settings.TTS_SETTINGS"
                                "reset" -> Settings.ACTION_PRIVACY_SETTINGS
                                "dev" -> Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS
                                "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                                else -> error("Неизвестный раздел")
                            }
                            runOnUiThread { try { startActivity(Intent(action)) } catch (_: Exception) { android.widget.Toast.makeText(this@RadikSettingsActivity,"Раздел недоступен",0).show() } }
                        }
                        "exit" -> runOnUiThread { finish() }
                        else -> error("Операция недоступна")
                    }
                    o
                } catch (e: Exception) { JSONObject().put("ok",false).put("message",e.message ?: "Ошибка") }
                runOnUiThread { if (alive) web.evaluateJavascript("window.reply($id,$result)",null) }
            }
        }
    }
    @Deprecated("TV navigation") override fun onBackPressed() { web.evaluateJavascript("window.back()",null) }
    override fun onDestroy() { alive=false; worker.shutdownNow(); web.removeJavascriptInterface("TV"); web.destroy(); super.onDestroy() }
}
