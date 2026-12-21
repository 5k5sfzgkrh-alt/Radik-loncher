package com.lighttv.launcher

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.StatFs
import android.os.Environment
import android.app.ActivityManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.provider.Settings
import android.webkit.*
import android.view.MotionEvent
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Local TV settings. Only allowlisted operations can cross the bridge. */
class RadikSettingsActivity : Activity() {
    private lateinit var web: WebView
    private val worker = Executors.newSingleThreadExecutor()
    private var alive = true
    private val protectedApps = setOf("com.v2ray.ang", "com.radik.ios.tv")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Keep a real, correctly coloured window visible while WebView starts.
        val launchColor = RadikThemeManager.pageBackground(this)
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(launchColor))
        window.decorView.setBackgroundColor(launchColor)
        val html = assets.open("settings_tv/index.html").bufferedReader().use { it.readText() }
        web = WebView(this)
        web.setBackgroundColor(launchColor)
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
        web.setBackgroundColor(android.graphics.Color.BLACK)
        setContentView(web)
        RadikSystemPointer.apply(this)
        web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }
    private fun shell(command: String): String {
        val p = ProcessBuilder("su", "0", "sh", "-c", command).redirectErrorStream(true).start()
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
                        "themeGet" -> o.put("theme", RadikThemeManager.current(this@RadikSettingsActivity).id)
                        "customColorsGet" -> o.put("colors", RadikThemeManager.customColors(this@RadikSettingsActivity))
                        "customColorsSave" -> {
                            RadikThemeManager.saveCustom(this@RadikSettingsActivity, JSONObject(value))
                            o.put("theme", RadikThemeManager.current(this@RadikSettingsActivity).id)
                        }
                        "themeSet" -> {
                            val selected = RadikThemeManager.set(this@RadikSettingsActivity, value.trim())
                            o.put("theme", selected.id)
                        }
                        "info" -> {
                            val m = ActivityManager.MemoryInfo()
                            (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(m)
                            val st = StatFs(Environment.getDataDirectory().path)
                            val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                            o.put("volume", if (maxVolume > 0) audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxVolume else 0)
                            o.put("ramTotal", m.totalMem / 1048576).put("ramUsed", (m.totalMem-m.availMem)/1048576)
                            o.put("diskTotal", st.totalBytes).put("diskUsed", st.totalBytes-st.availableBytes)
                            o.put("root", try { shell("id -u") == "0" } catch (_: Exception) { false })
                            o.put("adb", Settings.Global.getInt(contentResolver, "adb_enabled", 0) == 1)
                            o.put("adbTcp", try { shell("getprop service.adb.tcp.port") } catch (_: Exception) { "" })
                            o.put("ip", try { shell("ip route get 1.1.1.1 2>/dev/null | head -n 1") } catch (_: Exception) { "—" })
                            o.put("proxy", try { shell("settings get global http_proxy") } catch (_: Exception) { "" })
                            o.put("wifiEnabled", try { shell("settings get global wifi_on") == "1" } catch (_: Exception) { false })
                            o.put("bluetoothEnabled", try { shell("settings get global bluetooth_on") == "1" } catch (_: Exception) { false })
                            o.put("brightness", try { shell("settings get system screen_brightness").toInt() } catch (_: Exception) { 128 })
                            o.put("brightnessMode", try { shell("settings get system screen_brightness_mode").toInt() } catch (_: Exception) { 0 })
                            o.put("soundEffects", try { shell("settings get system sound_effects_enabled") == "1" } catch (_: Exception) { false })
                            o.put("autoTime", try { shell("settings get global auto_time") == "1" } catch (_: Exception) { false })
                            o.put("autoTimeZone", try { shell("settings get global auto_time_zone") == "1" } catch (_: Exception) { false })
                            o.put("locale", try { shell("getprop persist.sys.locale") } catch (_: Exception) { "" })
                            o.put("timezone", try { shell("getprop persist.sys.timezone") } catch (_: Exception) { "" })
                            o.put("displaySize", try { shell("wm size") } catch (_: Exception) { "Недоступно" })
                            o.put("displayDensity", try { shell("wm density") } catch (_: Exception) { "Недоступно" })
                            o.put("fingerprint", android.os.Build.FINGERPRINT)
                            o.put("kernel", System.getProperty("os.version"))
                            o.put("manufacturer", android.os.Build.MANUFACTURER)
                            o.put("brand", android.os.Build.BRAND)
                            o.put("model", android.os.Build.MODEL)
                            o.put("device", android.os.Build.DEVICE)
                            o.put("product", android.os.Build.PRODUCT)
                            o.put("board", android.os.Build.BOARD)
                            o.put("hardware", android.os.Build.HARDWARE)
                            o.put("display", android.os.Build.DISPLAY)
                            o.put("android", android.os.Build.VERSION.RELEASE)
                            o.put("sdk", android.os.Build.VERSION.SDK_INT)
                            o.put("abis", android.os.Build.SUPPORTED_ABIS.joinToString(", "))
                            o.put("boardPlatform", try { shell("getprop ro.board.platform") } catch (_: Exception) { "" })
                            o.put("bootHardware", try { shell("getprop ro.boot.hardware") } catch (_: Exception) { "" })
                            o.put("memSize", try { shell("getprop ro.boot.mem.size") } catch (_: Exception) { "" })
                            val installed = packageManager.getInstalledApplications(0)
                            val userApps = installed
                                .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
                                .sortedBy { packageManager.getApplicationLabel(it).toString().lowercase() }
                            o.put("apps", org.json.JSONArray(userApps.map {
                                JSONObject()
                                    .put("pkg", it.packageName)
                                    .put("name", packageManager.getApplicationLabel(it).toString())
                                    .put("protected", it.packageName in protectedApps)
                                    .put("launchable", packageManager.getLaunchIntentForPackage(it.packageName) != null)
                            }))
                            o.put("systemAppsExcluded", installed.count { (it.flags and ApplicationInfo.FLAG_SYSTEM) != 0 })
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
                        "device" -> {
                            val v = JSONObject(value)
                            val action = v.getString("action")
                            when (action) {
                                "wifi" -> {
                                    val enabled = v.getBoolean("enabled")
                                    shell(if (enabled) "svc wifi enable" else "svc wifi disable")
                                }
                                "bluetooth" -> {
                                    val enabled = v.getBoolean("enabled")
                                    shell(if (enabled) "svc bluetooth enable" else "svc bluetooth disable")
                                }
                                "brightness" -> {
                                    val n = v.getInt("value").coerceIn(0, 255)
                                    shell("settings put system screen_brightness $n")
                                }
                                "brightnessMode" -> {
                                    val n = v.getInt("value").coerceIn(0, 1)
                                    shell("settings put system screen_brightness_mode $n")
                                }
                                "soundEffects" -> {
                                    val n = if (v.getBoolean("enabled")) 1 else 0
                                    shell("settings put system sound_effects_enabled $n")
                                }
                                "autoTime" -> {
                                    val n = if (v.getBoolean("enabled")) 1 else 0
                                    shell("settings put global auto_time $n")
                                }
                                "autoTimeZone" -> {
                                    val n = if (v.getBoolean("enabled")) 1 else 0
                                    shell("settings put global auto_time_zone $n")
                                }
                                "adb" -> {
                                    val n = if (v.getBoolean("enabled")) 1 else 0
                                    shell("settings put global adb_enabled $n")
                                }
                                else -> error("Неизвестная настройка")
                            }
                        }
                        "global" -> {
                            val v = JSONObject(value); val k = v.getString("key"); val n = v.getString("value")
                            require(k in setOf("window_animation_scale","transition_animation_scale","animator_duration_scale","auto_time","auto_time_zone","always_finish_activities"))
                            require(n.matches(Regex("[a-zA-Z0-9.:_/-]{1,128}")))
                            shell("settings put global $k '$n'")
                        }
                        "proxy" -> {
                            val p = value.trim()
                            require(p == ":0" || p.matches(Regex("[a-zA-Z0-9.-]{1,253}:[0-9]{1,5}")))
                            if (p != ":0") require(p.substringAfterLast(':').toInt() in 1..65535)
                            shell("settings put global http_proxy '$p'")
                            o.put("proxy", shell("settings get global http_proxy"))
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
                        "uninstallApp" -> {
                            val p = pkg(value)
                            require(p !in protectedApps) { "Это приложение защищено от удаления" }
                            val appInfo = packageManager.getApplicationInfo(p, 0)
                            require((appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0) { "Системные приложения нельзя удалить из этого списка" }
                            val result = shell("pm uninstall --user 0 $p")
                            check(result.contains("Success", ignoreCase = true)) { result.ifBlank { "Удаление не подтверждено системой" } }
                            o.put("package", p).put("result", result)
                        }
                        "kill" -> shell("am kill-all")
                        "reboot" -> shell("reboot")
                        "recovery" -> shell("reboot recovery")
                        "sleep" -> shell("input keyevent 223")
                        "exit" -> runOnUiThread { finish() }
                        else -> error("Операция недоступна")
                    }
                    o
                } catch (e: Exception) { JSONObject().put("ok",false).put("message",e.message ?: "Ошибка") }
                runOnUiThread { if (alive) web.evaluateJavascript("window.reply($id,$result)",null) }
            }
        }
    }
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (::web.isInitialized && RadikWebViewMouseBridge.dispatch(web, event)) return true
        return super.dispatchTouchEvent(event)
    }

    @Deprecated("TV navigation") override fun onBackPressed() { web.evaluateJavascript("window.back()",null) }
    override fun onDestroy() { alive=false; worker.shutdownNow(); web.removeJavascriptInterface("TV"); web.destroy(); super.onDestroy() }
}
