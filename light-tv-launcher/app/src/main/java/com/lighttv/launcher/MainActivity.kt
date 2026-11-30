package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.Drawable
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    // Lumia / Windows Phone Metro: saturated flat tiles, generous typography, no rounded cards.
    private val bg = Color.rgb(16, 24, 32)
    private val surface = Color.rgb(35, 45, 55)
    private val focus = Color.rgb(0, 120, 215)
    private val accent = Color.rgb(0, 120, 215)
    private val white = Color.rgb(255, 255, 255)
    private val secondary = Color.rgb(190, 205, 218)
    private val tileBlue = Color.rgb(0, 120, 215)
    private val tileCyan = Color.rgb(0, 150, 190)
    private val tileGreen = Color.rgb(0, 160, 90)
    private val tileOrange = Color.rgb(220, 95, 25)
    private val tilePurple = Color.rgb(125, 70, 165)
    private val tileTeal = Color.rgb(0, 145, 135)
    private val tileRed = Color.rgb(190, 45, 55)
    private val prefs by lazy { getSharedPreferences("radik_launcher", MODE_PRIVATE) }
    private val tabButtons = mutableListOf<Button>()
    private var currentTab = TAB_HOME
    private var apps: List<LaunchableApp> = emptyList()
    private var appsLoaded = false
    private var appsLoading = false
    private var homeAppsContainer: LinearLayout? = null
    private var appsPageContainer: LinearLayout? = null
    private var appsCountLabel: TextView? = null
    private var settingsAppsContainer: LinearLayout? = null
    private var appsLoadingInfo: TextView? = null
    private val settingsSectionViews = mutableMapOf<String, View>()
    private var listMode = false
    private var appsPageLimit = 24
    private var weatherTile: TextView? = null
    private var weatherScreenCity: TextView? = null
    private var weatherScreenTemp: TextView? = null
    private var weatherScreenDesc: TextView? = null
    private var clockTile: TextView? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val startupStartedAt = SystemClock.elapsedRealtime()
    private var weatherBusy = false
    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            uiHandler.postDelayed(this, 60_000L)
        }
    }
    private val weatherTick = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) loadWeather()
            uiHandler.postDelayed(this, 30L * 60L * 1000L)
        }
    }
    private val initialWeatherLoad = Runnable {
        if (!isFinishing && !isDestroyed) loadWeather()
    }
    private val delayedAirPlaySetup = Runnable {
        if (!isFinishing && !isDestroyed && !prefs.getBoolean("airplay_boot_autostart_configured", false)) {
            configureAirPlayBootAutostart(showFeedback = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("РадикStartup", "onCreate")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        if (prefs.getString("weather_city", null).isNullOrBlank()) {
            prefs.edit().putString("weather_city", "Краснодар").apply()
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        // Do not rebuild the complete view hierarchy on every resume. The screen is
        // already created in onCreate; rebuilding here caused duplicate startup work.
        updateClock()
        uiHandler.removeCallbacks(clockTick)
        uiHandler.postDelayed(clockTick, 60_000L)
        uiHandler.removeCallbacks(weatherTick)
        uiHandler.postDelayed(weatherTick, 30L * 60L * 1000L)
        uiHandler.removeCallbacks(initialWeatherLoad)
        uiHandler.postDelayed(initialWeatherLoad, 60_000L)
        if (!prefs.getBoolean("airplay_boot_autostart_configured", false)) {
            uiHandler.removeCallbacks(delayedAirPlaySetup)
            uiHandler.postDelayed(delayedAirPlaySetup, 30_000L)
        }
    }

    override fun onPause() {
        uiHandler.removeCallbacks(clockTick)
        uiHandler.removeCallbacks(weatherTick)
        uiHandler.removeCallbacks(initialWeatherLoad)
        uiHandler.removeCallbacks(delayedAirPlaySetup)
        super.onPause()
    }

    // Show the first frame before asking PackageManager to enumerate apps or decode icons.
    // The scan runs off the UI thread and only the app-tile containers are refreshed afterwards.
    private fun render() {
        renderUi()
    }

    // Start package discovery only after Android has drawn the first interactive frame.
    private fun startAppIndexing() {
        if (appsLoaded || appsLoading || isFinishing || isDestroyed) return
        appsLoading = true
        Log.i("РадикStartup", "app-index-start +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
        Thread({
            // PackageManager and icon decoding must never compete with input/render work.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val loaded = try { loadLaunchableApps() } catch (e: Exception) {
                Log.w("РадикStartup", "app-index-failed", e)
                emptyList()
            }
            Log.i("РадикStartup", "app-index-finished count=${loaded.size} +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
            runOnUiThread {
                if (isFinishing || isDestroyed) {
                    appsLoading = false
                    return@runOnUiThread
                }
                apps = loaded
                appsLoaded = true
                appsLoading = false
                refreshAppTiles(refreshSettings = true)
            }
        }, "radik-app-index").start()
    }

    // Update only the app grids. Do not replace the Activity's entire view hierarchy
    // when the background package scan completes: that can steal focus and cause jank.
    private fun refreshAppTiles(refreshSettings: Boolean = false) {
        homeAppsContainer?.let { container ->
            container.removeAllViews()
            val quick = apps.filter { isFavorite(it.packageName) && !isHidden(it.packageName) }.take(4)
                .ifEmpty { apps.filterNot { isHidden(it.packageName) }.take(4) }
            renderApps(container, quick)
        }
        appsPageContainer?.let { container ->
            container.removeAllViews()
            val visibleApps = apps.filterNot { isHidden(it.packageName) }
            renderApps(container, visibleApps.take(appsPageLimit))
            if (visibleApps.size > appsPageLimit && currentTab == TAB_APPS) {
                container.addView(metroButton("ПОКАЗАТЬ ЕЩЁ 24  ↓", tilePurple) {
                    appsPageLimit += 24
                    render()
                }, LinearLayout.LayoutParams(-1, 54).apply { setMargins(4, 8, 4, 8) })
            }
        }
        appsCountLabel?.text = appCountText(apps.size)
        if (refreshSettings) settingsAppsContainer?.let { renderAppVisibilityRows(it) }
        appsLoadingInfo?.let { (it.parent as? ViewGroup)?.removeView(it) }
        appsLoadingInfo = null
    }

    private fun renderUi() {
        homeAppsContainer = null
        appsPageContainer = null
        appsCountLabel = null
        settingsAppsContainer = null
        appsLoadingInfo = null
        weatherScreenCity = null
        weatherScreenTemp = null
        weatherScreenDesc = null
        settingsSectionViews.clear()
        tabButtons.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(34, 18, 34, 14)
            setBackgroundColor(bg)
            isFocusableInTouchMode = true
        }
        val masthead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(2, 0, 2, 8)
        }
        masthead.addView(TextView(this).apply {
            text = "radik"
            textSize = 34f
            letterSpacing = -0.055f
            setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        masthead.addView(TextView(this).apply {
            text = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(Date()).uppercase(Locale("ru"))
            textSize = 12f
            letterSpacing = 0.08f
            setTextColor(secondary)
        })
        root.addView(masthead)

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 2, 0, 12)
        }
        addTab(tabs, "Главная", TAB_HOME)
        addTab(tabs, "Приложения", TAB_APPS)
        addTab(tabs, "Настройки", TAB_SETTINGS)
        addTab(tabs, "Погода", TAB_WEATHER)
        addTab(tabs, "О Радик", TAB_ABOUT)
        root.addView(tabs)

        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 4, 0, 8)
        }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        when (currentTab) {
            TAB_HOME -> renderHomeScreen(content)
            TAB_APPS -> {
                val appsHeader = pageTitle("ПРИЛОЖЕНИЯ", appCountText(apps.size))
                appsCountLabel = appsHeader.getChildAt(1) as? TextView
                content.addView(appsHeader)
                val toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL }
                toolbar.addView(sectionTitle("Все приложения"), LinearLayout.LayoutParams(0, -2, 1f))
                toolbar.addView(metroButton(if (listMode) "ПЛИТКИ  ▦" else "СПИСОК  ≡", tilePurple) {
                    listMode = !listMode
                    render()
                }, LinearLayout.LayoutParams(170, 46).apply { setMargins(6, 4, 4, 8) })
                content.addView(toolbar)
                appsPageContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                content.addView(appsPageContainer)
                val visibleApps = apps.filterNot { isHidden(it.packageName) }
                renderApps(appsPageContainer!!, visibleApps.take(appsPageLimit))
                if (visibleApps.size > appsPageLimit) {
                    appsPageContainer!!.addView(metroButton("ПОКАЗАТЬ ЕЩЁ 24  ↓", tilePurple) {
                        appsPageLimit += 24
                        render()
                    }, LinearLayout.LayoutParams(-1, 54).apply { setMargins(4, 8, 4, 8) })
                }
            }
            TAB_SETTINGS -> {
                content.addView(pageTitle("НАСТРОЙКИ", "ТЕЛЕВИЗОР И RADIQ LAUNCHER"))
                val settingsLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.TOP }
                val rail = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 0, 12, 0) }
                listOf("ОБЩИЕ", "ПОГОДА", "ПРИЛОЖЕНИЯ", "ANDROID", "AIRPLAY", "DOLPHIN").forEachIndexed { index, label ->
                    val colors = intArrayOf(tileBlue, tileTeal, tileOrange, tilePurple, tileGreen, tileRed)
                    val item = TextView(this).apply {
                        text = label
                        textSize = 11f
                        letterSpacing = 0.05f
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        setTextColor(white)
                        setPadding(12, 0, 8, 0)
                        background = flat(colors[index])
                        isFocusable = true
                        isClickable = true
                        setOnFocusChangeListener { v, focused -> v.background = if (focused) focusedTile(colors[index]) else flat(colors[index]) }
                        setOnClickListener { settingsLayout.getChildAt(1)?.requestFocus() }
                    }
                    rail.addView(item, LinearLayout.LayoutParams(142, 48).apply { setMargins(0, 0, 0, 7) })
                }
                val settingsBody = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                settingsLayout.addView(rail, LinearLayout.LayoutParams(154, -2))
                settingsLayout.addView(settingsBody, LinearLayout.LayoutParams(0, -2, 1f))
                content.addView(settingsLayout)
                renderSettings(settingsBody)
                val sectionKeys = listOf("ОБЩИЕ", "ПОГОДА", "ПРИЛОЖЕНИЯ", "ANDROID", "AIRPLAY", "DOLPHIN")
                for (index in 0 until rail.childCount) {
                    rail.getChildAt(index).setOnClickListener {
                        val target = settingsSectionViews[sectionKeys[index]] ?: return@setOnClickListener
                        scroll.post {
                            val targetY = settingsLayout.top + settingsBody.top + target.top
                            scroll.smoothScrollTo(0, targetY)
                        }
                    }
                }
            }
            TAB_WEATHER -> renderWeatherScreen(content)
            TAB_ABOUT -> renderAboutScreen(content)
        }

        root.addView(TextView(this).apply {
            text = "◀ ▶  РАЗДЕЛЫ     ▲ ▼  ПЛИТКИ     OK  ОТКРЫТЬ     УДЕРЖАТЬ OK  ИЗБРАННОЕ"
            textSize = 10f
            letterSpacing = 0.02f
            setTextColor(secondary)
            setPadding(4, 8, 4, 0)
        })
        setContentView(root)
        root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                Log.i("РадикStartup", "first-frame +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
                root.postOnAnimation { uiHandler.postDelayed({ startAppIndexing() }, 250L) }
                return true
            }
        })
        if (tabButtons.isNotEmpty()) tabButtons.getOrNull(currentTab)?.requestFocus() else root.requestFocus()
    }

        private fun pageTitle(title: String, subtitle: String) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(2, 8, 2, 10)
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 31f
            letterSpacing = -0.04f
            setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        })
        addView(TextView(this@MainActivity).apply {
            text = subtitle
            textSize = 10f
            letterSpacing = 0.13f
            setTextColor(secondary)
            setPadding(2, 3, 0, 0)
        })
    }

        private fun metroButton(label: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 14f
        includeFontPadding = false
        minHeight = 0
        setTextColor(white)
        background = flat(color)
        stateListAnimator = null
        setPadding(14, 10, 14, 10)
        setOnFocusChangeListener { view, focused ->
            view.background = if (focused) focusedTile(color) else flat(color)
            val scale = focusScale()
            view.scaleX = if (focused) scale else 1f
            view.scaleY = if (focused) scale else 1f
            view.elevation = if (focused && scale > 1f) 10f else 0f
        }
        setOnClickListener { action() }
    }

        private fun renderHomeScreen(parent: LinearLayout) {
        parent.addView(pageTitle("ХОРОШЕГО ВЕЧЕРА", "ВСЁ ВАЖНОЕ — НА ОДНОМ ЭКРАНЕ"))
        val dashboard = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val clock = metroButton("", tileBlue) { openSystemSettings("Дата и время", listOf(Settings.ACTION_DATE_SETTINGS, Settings.ACTION_SETTINGS)) }
        clock.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
        clock.textSize = 34f
        clock.setPadding(22, 16, 12, 14)
        clock.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date()) + "\n" +
            SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(Date()).uppercase(Locale("ru")) + "\nЧАСЫ"
        clockTile = clock
        left.addView(clock, LinearLayout.LayoutParams(0, 168, 1f).apply { setMargins(4, 4, 6, 6) })
        left.addView(metroButton("▦  ПРИЛОЖЕНИЯ", tileOrange) { currentTab = TAB_APPS; render() },
            LinearLayout.LayoutParams(-1, 82).apply { setMargins(4, 4, 6, 4) })
        dashboard.addView(left, LinearLayout.LayoutParams(0, -2, 1.15f))

        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val weather = metroButton("", tileTeal) { currentTab = TAB_WEATHER; render() }
        weather.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
        weather.textSize = 19f
        weather.setPadding(20, 14, 12, 12)
        weather.text = "☼  ПОГОДА\n${prefs.getString("weather_temp", "—")}  ${prefs.getString("weather_desc", "Загрузка…")}\n${prefs.getString("weather_city", "Краснодар")}"
        weatherTile = weather
        right.addView(weather, LinearLayout.LayoutParams(-1, 112).apply { setMargins(6, 4, 4, 6) })
        right.addView(metroButton("⚙  НАСТРОЙКИ", tilePurple) { currentTab = TAB_SETTINGS; render() },
            LinearLayout.LayoutParams(-1, 64).apply { setMargins(6, 4, 4, 6) })
        right.addView(metroButton("ℹ  О RADIQ", tileGreen) { currentTab = TAB_ABOUT; render() },
            LinearLayout.LayoutParams(-1, 64).apply { setMargins(6, 4, 4, 4) })
        dashboard.addView(right, LinearLayout.LayoutParams(0, -2, 1f))
        parent.addView(dashboard)

        parent.addView(sectionTitle("ИЗБРАННОЕ  /  БЫСТРЫЙ ДОСТУП"))
        homeAppsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(homeAppsContainer)
        val quick = apps.filter { isFavorite(it.packageName) && !isHidden(it.packageName) }.take(4)
            .ifEmpty { apps.filterNot { isHidden(it.packageName) }.take(4) }
        renderApps(homeAppsContainer!!, quick)
        if (!appsLoaded) {
            val loadingInfo = info(if (appsLoading) "Загружаем плитки приложений…" else "Подготавливаем приложения…")
            appsLoadingInfo = loadingInfo
            parent.addView(loadingInfo)
        }
    }

        private fun renderWeatherScreen(parent: LinearLayout) {
        parent.addView(pageTitle("ПОГОДА", "ПОДРОБНО О ПОГОДЕ В ВАШЕМ ГОРОДЕ"))
        val city = prefs.getString("weather_city", "Краснодар") ?: "Краснодар"
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(24, 20, 24, 20)
            background = flat(tileBlue)
        }
        val details = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val cityText = TextView(this).apply {
            text = city.uppercase(Locale("ru"))
            textSize = 15f; letterSpacing = 0.1f; setTextColor(white)
        }
        weatherScreenCity = cityText
        details.addView(cityText)
        val temperatureText = TextView(this).apply {
            text = prefs.getString("weather_temp", "—") ?: "—"
            textSize = 70f; setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        }
        weatherScreenTemp = temperatureText
        details.addView(temperatureText)
        val descriptionText = TextView(this).apply {
            text = prefs.getString("weather_desc", "Загрузка прогноза…") ?: "Загрузка прогноза…"
            textSize = 19f; setTextColor(white)
        }
        weatherScreenDesc = descriptionText
        details.addView(descriptionText)
        panel.addView(details, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(TextView(this).apply { text = "☼"; textSize = 76f; setTextColor(white) })
        parent.addView(panel, LinearLayout.LayoutParams(-1, 190).apply { setMargins(4, 4, 4, 12) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(metroButton("ГОРОД", tileTeal) { chooseWeatherCity() },
            LinearLayout.LayoutParams(0, 58, 1f).apply { setMargins(4, 4, 6, 4) })
        actions.addView(metroButton("ОБНОВИТЬ", tileOrange) {
            prefs.edit().remove("weather_updated").apply(); loadWeather(force = true)
        }, LinearLayout.LayoutParams(0, 58, 1f).apply { setMargins(6, 4, 4, 4) })
        parent.addView(actions)
        parent.addView(info("Источник: ${prefs.getString("weather_source", "ProjectEOL") ?: "ProjectEOL"} · автоматическое обновление каждые 30 минут"))
    }

        private fun renderAboutScreen(parent: LinearLayout) {
        parent.addView(pageTitle("О RADIQ", "ВАШ ТЕЛЕВИЗОР — ВАШИ ПРАВИЛА"))
        val hero = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(26, 18, 26, 18)
            background = flat(tileBlue)
        }
        hero.addView(TextView(this).apply {
            text = "R"
            textSize = 86f
            setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        })
        hero.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(20, 0, 0, 0)
            addView(TextView(this@MainActivity).apply { text = "RADIQ LAUNCHER 2.0"; textSize = 23f; setTextColor(white) })
            addView(TextView(this@MainActivity).apply { text = "WINDOWS PHONE / LUMIA METRO"; textSize = 11f; letterSpacing = 0.12f; setTextColor(white) })
        })
        parent.addView(hero, LinearLayout.LayoutParams(-1, 190).apply { setMargins(4, 4, 4, 12) })
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("ПЛИТКИ" to tileTeal, "ПОГОДА" to tileOrange, "AIRPLAY" to tilePurple, "ПРОВОДНИК" to tileGreen).forEach { (label, color) ->
            row.addView(TextView(this).apply { text = label; gravity = android.view.Gravity.CENTER; textSize = 12f; setTextColor(white); background = flat(color) },
                LinearLayout.LayoutParams(0, 58, 1f).apply { setMargins(3, 3, 3, 3) })
        }
        parent.addView(row)
        parent.addView(info("Пять экранов: главная, приложения, настройки, подробная погода и информация о Радик. Управление — только пультом: стрелки, OK и Назад."))
    }

        private fun addTab(parent: LinearLayout, label: String, tab: Int) {
        val b = Button(this).apply {
            text = label.uppercase(Locale("ru"))
            isAllCaps = false
            textSize = 11f
            letterSpacing = 0.025f
            setTextColor(white)
            background = flat(if (currentTab == tab) tileBlue else surface)
            stateListAnimator = null
            setOnFocusChangeListener { view, focused ->
                val color = if (currentTab == tab) tileBlue else surface
                view.background = if (focused) focusedTile(color) else flat(color)
                view.scaleX = if (focused) 1.025f else 1f
                view.scaleY = if (focused) 1.025f else 1f
            }
            setOnClickListener { currentTab = tab; render() }
        }
        tabButtons.add(b)
        parent.addView(b, LinearLayout.LayoutParams(0, 42, 1f).apply { setMargins(0, 0, 7, 0) })
    }

        private fun renderApps(parent: LinearLayout, list: List<LaunchableApp>) {
        if (list.isEmpty()) {
            val empty = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                setPadding(20, 30, 20, 30)
                background = flat(surface)
            }
            empty.addView(TextView(this).apply { text = "✦"; textSize = 38f; setTextColor(accent); gravity = android.view.Gravity.CENTER })
            empty.addView(info(if (appsLoading || !appsLoaded) "Загружаем приложения телевизора…" else "Приложения для запуска не найдены."))
            parent.addView(empty)
            return
        }
        if (listMode) {
            val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            list.forEach { app ->
                val b = metroButton((if (isFavorite(app.packageName)) "★  " else "   ") + app.label, tileColor(app.packageName, app.label)) { launch(app) }
                b.gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                b.textSize = 16f
                val density = resources.displayMetrics.density
                val iconSize = (38 * density).toInt()
                app.icon.setBounds(0, 0, iconSize, iconSize)
                b.setCompoundDrawables(app.icon, null, null, null)
                b.compoundDrawablePadding = (14 * density).toInt()
                b.setOnLongClickListener {
                    prefs.edit().putBoolean("fav_" + app.packageName, !isFavorite(app.packageName)).apply()
                    Toast.makeText(this@MainActivity, if (isFavorite(app.packageName)) "Добавлено в избранное" else "Удалено из избранного", Toast.LENGTH_SHORT).show()
                    render(); true
                }
                listBox.addView(b, LinearLayout.LayoutParams(-1, 64).apply { setMargins(4, 3, 4, 3) })
            }
            parent.addView(listBox)
            return
        }

        // Four-column Metro grid with deliberate 2x1 / 1x1 tile rhythm.
        val grid = android.widget.GridLayout(this).apply { columnCount = 4; useDefaultMargins = false; alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS }
        list.forEachIndexed { index, app ->
            val color = tileColor(app.packageName, app.label)
            val wide = index % 5 == 0 || index % 5 == 3
            val b = metroButton((if (isFavorite(app.packageName)) "★  " else "") + app.label, color) { launch(app) }
            b.textSize = 13f
            b.gravity = android.view.Gravity.CENTER
            val density = resources.displayMetrics.density
            val iconSize = (if (wide) 34 else 42) * density
            app.icon.setBounds(0, 0, iconSize.toInt(), iconSize.toInt())
            b.setCompoundDrawables(null, app.icon, null, null)
            b.compoundDrawablePadding = (6 * density).toInt()
            b.maxLines = 2
            b.ellipsize = android.text.TextUtils.TruncateAt.END
            b.setOnLongClickListener {
                prefs.edit().putBoolean("fav_" + app.packageName, !isFavorite(app.packageName)).apply()
                Toast.makeText(this@MainActivity, if (isFavorite(app.packageName)) "Добавлено в избранное" else "Удалено из избранного", Toast.LENGTH_SHORT).show()
                render(); true
            }
            grid.addView(b, android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = if (wide) 146 else 132
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, if (wide) 2 else 1, 1f)
                setMargins(4, 4, 4, 4)
            })
        }
        parent.addView(grid)
    }

    private fun focusScale(): Float = when (prefs.getString("animation_mode", "metro")) {
        "economy" -> 1f
        "maximum" -> 1.055f
        else -> 1.025f
    }

    private fun updateClock() {
        val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        val date = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(Date()).uppercase(Locale("ru"))
        clockTile?.text = "$time\n$date\nЧАСЫ"
    }

    private fun updateWeatherTile() {
        val city = prefs.getString("weather_city", "").orEmpty().ifBlank { "Выберите город" }
        val temp = prefs.getString("weather_temp", "—") ?: "—"
        val desc = prefs.getString("weather_desc", "Нет данных") ?: "Нет данных"
        weatherTile?.text = "ПОГОДА  ·  ${prefs.getString("weather_source", "ProjectEOL") ?: "ProjectEOL"}\\n$temp  $desc\\n$city"
        weatherScreenCity?.text = city.uppercase(Locale("ru"))
        weatherScreenTemp?.text = temp
        weatherScreenDesc?.text = desc
    }

    private fun loadWeather(force: Boolean = false) {
        val city = prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" }
        if (weatherBusy) { updateWeatherTile(); return }
        val last = prefs.getLong("weather_updated", 0L)
        val cachedCity = prefs.getString("weather_city_resolved", "")
        if (!force && cachedCity == city && System.currentTimeMillis() - last < 30L * 60L * 1000L) {
            updateWeatherTile()
            return
        }
        weatherBusy = true
        Thread {
            var message = "Нет данных"
            try {
                val coordinates = resolveWeatherCoordinates(city)
                val forecast = fetchEolForecast(coordinates.first, coordinates.second)
                val tempKelvin = findNumber(forecast, listOf(
                    "surface.air_temperature_2m", "air_temperature_2m", "temperature_2m",
                    "temperature", "temp"
                )) ?: throw IllegalStateException("В ответе ProjectEOL нет surface.air_temperature_2m")
                // ProjectEOL publishes this field in kelvin; convert explicitly to Celsius.
                val tempCelsius = if (tempKelvin > 150.0) tempKelvin - 273.15 else tempKelvin
                val temp = tempCelsius.roundToInt().toString() + "°"
                val desc = describeEolForecast(forecast)
                if (prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" } == city) {
                    prefs.edit().putString("weather_temp", temp).putString("weather_desc", desc)
                        .putString("weather_source", "ProjectEOL")
                        .putString("weather_city_resolved", city)
                        .putLong("weather_updated", System.currentTimeMillis()).apply()
                }
                message = desc
            } catch (e: Exception) {
                message = e.message ?: "Нет соединения"
                // Open-Meteo remains a fallback if ProjectEOL is unavailable.
                try {
                    if (prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" } != city) throw InterruptedException("Город изменён")
                    val coordinates = resolveWeatherCoordinates(city)
                    val data = fetchJson("https://api.open-meteo.com/v1/forecast?latitude=${coordinates.first}&longitude=${coordinates.second}&current=temperature_2m,weather_code&timezone=auto")
                    val current = data.getJSONObject("current")
                    val temp = current.getDouble("temperature_2m").toInt().toString() + "°"
                    val desc = weatherDescription(current.getInt("weather_code"))
                    if (prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" } == city) {
                        prefs.edit().putString("weather_temp", temp).putString("weather_desc", desc)
                            .putString("weather_source", "Open-Meteo (резерв)")
                            .putString("weather_city_resolved", city)
                            .putLong("weather_updated", System.currentTimeMillis()).apply()
                    }
                    message = desc
                } catch (_: Exception) { }
            }
            runOnUiThread {
                weatherBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val currentCity = prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" }
                if (currentCity != city) {
                    prefs.edit().remove("weather_temp")
                        .remove("weather_desc")
                        .remove("weather_source")
                        .remove("weather_updated")
                        .remove("weather_city_resolved")
                        .apply()
                    loadWeather(force = true)
                    return@runOnUiThread
                }
                if (prefs.getString("weather_city_resolved", null) != city) {
                    prefs.edit().putString("weather_temp", "—")
                        .putString("weather_desc", message)
                        .putString("weather_source", "Нет данных")
                        .remove("weather_updated")
                        .remove("weather_city_resolved")
                        .apply()
                }
                updateWeatherTile()
            }
        }.start()
    }

    // Resolve the user-selected city instead of silently using fixed Krasnodar coordinates.
    // Open-Meteo's public geocoding endpoint is used only for place-name lookup; weather
    // values still come from ProjectEOL, with Open-Meteo retained as a forecast fallback.
    private fun resolveWeatherCoordinates(city: String): Pair<Double, Double> {
        val encoded = URLEncoder.encode(city, "UTF-8")
        val geocoding = fetchJson(
            "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=1&language=ru&format=json"
        )
        val results = geocoding.optJSONArray("results")
            ?: throw IllegalStateException("Город «$city» не найден")
        if (results.length() == 0) throw IllegalStateException("Город «$city» не найден")
        val place = results.getJSONObject(0)
        if (!place.has("latitude") || !place.has("longitude")) {
            throw IllegalStateException("Геокодер не вернул координаты города «$city»")
        }
        return Pair(place.getDouble("latitude"), place.getDouble("longitude"))
    }

    // ProjectEOL is a Russian weather-data service. Its public MCP endpoint is available
    // without an API key; calls are deliberately infrequent and cached by the launcher.
    private fun fetchEolForecast(lat: Double, lon: Double): JSONObject {
        val endpoint = "https://weatherapi.projecteol.ru/mcp/"
        var sessionId: String? = null

        fun postMcp(payload: JSONObject, protocolVersion: String? = null): String {
            val connection = URL(endpoint).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json, text/event-stream")
            if (protocolVersion != null) connection.setRequestProperty("MCP-Protocol-Version", protocolVersion)
            sessionId?.let { connection.setRequestProperty("Mcp-Session-Id", it) }
            connection.connectTimeout = 10000
            connection.readTimeout = 20000
            return try {
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                if (code !in 200..299) {
                    val error = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                    throw IllegalStateException("ProjectEOL HTTP $code: ${error.take(300)}")
                }
                connection.getHeaderField("Mcp-Session-Id")?.let { sessionId = it }
                connection.inputStream.bufferedReader().use { it.readText() }
            } finally {
                connection.disconnect()
            }
        }

        fun parseRpc(raw: String): JSONObject {
            val data = raw.lineSequence()
                .filter { it.startsWith("data:") }
                .map { it.removePrefix("data:").trim() }
                .lastOrNull { it.isNotBlank() }
            return JSONObject(data ?: raw.trim())
        }

        // Complete the MCP lifecycle before calling a tool.
        val initialize = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "initialize")
            .put("params", JSONObject()
                .put("protocolVersion", "2024-11-05")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "Радик Launcher").put("version", "1.8")))
        val initResponse = parseRpc(postMcp(initialize))
        if (initResponse.has("error")) {
            throw IllegalStateException("ProjectEOL MCP initialize: " + initResponse.optJSONObject("error")?.optString("message"))
        }

        postMcp(JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/initialized"), "2024-11-05")

        val call = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/call")
            .put("params", JSONObject()
                .put("name", "get_weather_forecast")
                .put("arguments", JSONObject()
                    .put("latitude", lat)
                    .put("longitude", lon)
                    .put("hours", 1)))
        val callResponse = parseRpc(postMcp(call, "2024-11-05"))
        if (callResponse.has("error")) {
            throw IllegalStateException("ProjectEOL MCP: " + callResponse.optJSONObject("error")?.optString("message"))
        }
        val result = callResponse.optJSONObject("result")
            ?: throw IllegalStateException("ProjectEOL вернул пустой ответ")
        if (result.optBoolean("isError")) {
            val content = result.optJSONArray("content")
            val detail = content?.optJSONObject(0)?.optString("text").orEmpty()
            throw IllegalStateException("ProjectEOL: ${detail.ifBlank { "ошибка инструмента" }}")
        }
        val content = result.optJSONArray("content")
        val text = content?.optJSONObject(0)?.optString("text")
        if (text.isNullOrBlank()) return result
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            JSONObject().put("forecast_text", text)
        }
    }

    private fun findNumber(root: JSONObject, keys: List<String>): Double? {
        for (key in keys) {
            val value = root.opt(key)
            if (value is Number) return value.toDouble()
        }
        val values = root.optJSONObject("values")
        if (values != null) {
            for (key in keys) {
                val value = values.opt(key)
                if (value is Number) return value.toDouble()
                if (value is JSONObject) {
                    val nested = value.opt("value")
                    if (nested is Number) return nested.toDouble()
                }
            }
            val wanted = keys.map { it.substringAfterLast('.') }.toSet()
            val iterator = values.keys()
            while (iterator.hasNext()) {
                val key = iterator.next()
                if (key.substringAfterLast('.') in wanted) {
                    val value = values.opt(key)
                    if (value is Number) return value.toDouble()
                    if (value is JSONObject) {
                        val nested = value.opt("value")
                        if (nested is Number) return nested.toDouble()
                    }
                }
            }
        }
        val text = root.optString("forecast_text", "")
        val match = Regex("(?:air_temperature_2m|temperature_2m|temperature|temp)[^0-9-]{0,20}(-?\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE).find(text)
        return match?.groupValues?.getOrNull(1)?.toDoubleOrNull()
    }

    private fun describeEolForecast(root: JSONObject): String {
        val text = root.optString("forecast_text", "").lowercase(Locale.ROOT)
        val cloud = findNumber(root, listOf("cloud_area_fraction"))
        val rain = findNumber(root, listOf("precipitation_amount", "precipitation_flux"))
        return when {
            text.contains("snow") || text.contains("снег") -> "Снег"
            text.contains("rain") || text.contains("дожд") || (rain != null && rain > 0.0) -> "Осадки"
            cloud != null && cloud < 20 -> "Ясно"
            cloud != null && cloud < 70 -> "Облачно"
            cloud != null -> "Пасмурно"
            else -> "Прогноз получен"
        }
    }

    private fun fetchJson(address: String): JSONObject {
        val c = URL(address).openConnection() as HttpURLConnection
        c.connectTimeout = 7000
        c.readTimeout = 7000
        return try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP " + c.responseCode)
            JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally { c.disconnect() }
    }

    private fun weatherDescription(code: Int): String = when (code) {
        0 -> "Ясно"
        1, 2 -> "Переменная облачность"
        3 -> "Облачно"
        45, 48 -> "Туман"
        in 51..57 -> "Морось"
        in 61..67, in 80..82 -> "Дождь"
        in 71..77, 85, 86 -> "Снег"
        in 95..99 -> "Гроза"
        else -> "Погода"
    }

    private fun chooseWeatherCity() {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setSingleLine(true)
            hint = "Например, Berlin"
            setText(prefs.getString("weather_city", ""))
        }
        AlertDialog.Builder(this).setTitle("Город для погоды")
            .setMessage("Введите город вручную. Геолокация телевизора не используется.")
            .setView(field)
            .setPositiveButton("Сохранить") { _, _ ->
                val city = field.text.toString().trim()
                if (city.isNotBlank()) {
                    prefs.edit().putString("weather_city", city)
                        .remove("weather_updated")
                        .remove("weather_temp")
                        .remove("weather_desc")
                        .remove("weather_source")
                        .remove("weather_city_resolved")
                        .apply()
                    loadWeather(force = true)
                    updateWeatherTile()
                }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun renderSettings(parent: LinearLayout) {
        addSettingsSection(parent, "ОБЩИЕ", "Настройки лаунчера")
        val animation = Button(this).apply {
            text = "Анимация: ${when (prefs.getString("animation_mode", "metro")) { "economy" -> "Экономная"; "maximum" -> "Максимальная"; else -> "Metro" }}"
            isAllCaps = false
            setTextColor(white)
            background = flat(accent)
            setOnClickListener {
                val labels = arrayOf("Экономная", "Metro", "Максимальная")
                val values = arrayOf("economy", "metro", "maximum")
                val current = values.indexOf(prefs.getString("animation_mode", "metro")).coerceAtLeast(0)
                AlertDialog.Builder(this@MainActivity).setTitle("Анимация интерфейса")
                    .setSingleChoiceItems(labels, current) { dialog, which ->
                        prefs.edit().putString("animation_mode", values[which]).apply()
                        dialog.dismiss()
                        render()
                    }.setNegativeButton("Отмена", null).show()
            }
        }
        parent.addView(animation, LinearLayout.LayoutParams(-1, 48).apply { setMargins(0, 4, 0, 8) })
        val weather = Button(this).apply {
            text = "Выбрать город погоды"
            isAllCaps = false
            setTextColor(white)
            background = flat(Color.rgb(0, 120, 215))
            setOnClickListener { chooseWeatherCity() }
        }
        parent.addView(weather, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 4, 0, 8) })
        settingsSectionViews["ПОГОДА"] = weather
        val weatherSourceButton = Button(this).apply {
            text = "Обновить данные ProjectEOL"
            isAllCaps = false
            setTextColor(white)
            background = flat(Color.rgb(220, 60, 35))
            setOnClickListener { loadWeather(force = true) }
        }
        parent.addView(weatherSourceButton, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 0, 0, 8) })
        parent.addView(info("Основной источник: ProjectEOL. Резервный источник: Open-Meteo. Для прогноза нужен доступ телевизора к интернету; API-ключ вручную вводить не требуется."))
        val refresh = Button(this).apply {
            text = "Обновить погоду сейчас"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { prefs.edit().remove("weather_updated").apply(); loadWeather(force = true) }
        }
        parent.addView(refresh, LinearLayout.LayoutParams(-1, 48).apply { setMargins(0, 0, 0, 12) })
        parent.addView(info("Радик Launcher 2.0 — главный экран, приложения и быстрый доступ к настройкам Android."))

        parent.addView(sectionTitle("Инструменты Радик 2.0"))
        parent.addView(info("Файловый проводник работает в режиме просмотра. Защищённые каталоги доступны только если Root разрешён прошивкой."))
        val fileManager = Button(this).apply {
            text = "Открыть файловый проводник"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { startActivity(Intent(this@MainActivity, FileManagerActivity::class.java)) }
        }
        parent.addView(fileManager, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 12) })

        addSettingsSection(parent, "ANDROID", "Полные настройки Android")
        parent.addView(info("Открываются только стандартные экраны, которые доступны в прошивке телевизора. Если производитель не предусмотрел отдельный экран, будет открыта общая страница настроек."))
        addSystemSetting(parent, "Все настройки Android", Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Сеть и Wi-Fi", Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)
        addSystemSetting(parent, "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Приложения и разрешения", Settings.ACTION_APPLICATION_SETTINGS, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
        addSystemSetting(parent, "Экран", Settings.ACTION_DISPLAY_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Звук", Settings.ACTION_SOUND_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Дата и время", Settings.ACTION_DATE_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Язык и ввод", Settings.ACTION_LOCALE_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "О телевизоре", Settings.ACTION_DEVICE_INFO_SETTINGS, Settings.ACTION_SETTINGS)

        addSettingsSection(parent, "DOLPHIN", "Заводской Dolphin TV Launcher")
        parent.addView(info("Можно отключить Dolphin или убрать его из списка приложений пользователя 0. Перед операцией проверяются ROOT, текущий HOME и путь системного APK. Файл в /system не удаляется; доступно восстановление."))
        val rootCheck = Button(this).apply {
            text = "Проверить ROOT и найти Dolphin"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { diagnoseRootAndDolphin() }
        }
        parent.addView(rootCheck, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 4, 0, 6) })

        val disableStock = Button(this).apply {
            text = "Отключить Dolphin Launcher (ROOT)"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { confirmDisableDolphin() }
        }
        parent.addView(disableStock, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 6, 0, 6) })
        val removeStock = Button(this).apply {
            text = "Удалить Dolphin для пользователя (ROOT)"
            isAllCaps = false
            setTextColor(white)
            background = flat(Color.rgb(150, 55, 45))
            setOnClickListener { confirmRemoveDolphinForUser() }
        }
        parent.addView(removeStock, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 6, 0, 6) })
        val enableStock = Button(this).apply {
            text = "Восстановить Dolphin Launcher"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { restoreDolphin() }
        }
        parent.addView(enableStock, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 0, 0, 10) })

        addSettingsSection(parent, "AIRPLAY", "AirPlay с iPhone")
        parent.addView(info("Автозапуск при включении телевизора выполняет сам AirPlay Receiver через свой BootReceiver и фоновую службу. Радик проверяет наличие этих компонентов и включает штатный параметр boot_auto_start; экран приёмника не будет открываться поверх главного меню."))
        val airplayAutoStart = Button(this).apply {
            text = "Проверить и включить автозапуск AirPlay (ROOT)"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { configureAirPlayBootAutostart(showFeedback = true) }
        }
        parent.addView(airplayAutoStart, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 6) })
        val airplay = Button(this).apply {
            text = "Запустить AirPlay Receiver"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { openAirPlayReceiver() }
        }
        parent.addView(airplay, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 10) })

        addSettingsSection(parent, "ПРИЛОЖЕНИЯ", "Видимость приложений")
        settingsAppsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(settingsAppsContainer)
        renderAppVisibilityRows(settingsAppsContainer!!)
        val home = Button(this).apply {
            text = "Выбрать приложение главного экрана Android"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener {
                try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
        }
        parent.addView(home, LinearLayout.LayoutParams(-1, 58).apply { setMargins(0, 14, 0, 8) })
        parent.addView(info("Штатный лаунчер телевизора пока сохранён для аварийного возврата. После проверки HOME и восстановления мы отдельно подготовим безопасное переключение.\n\nСистемные службы: по имеющемуся отчёту нет ни одной службы, чья ненужность и отсутствие зависимостей доказаны. Здесь ничего не отключается.\n\nПрофиль устройства будет отображаться после проверки аппаратных данных. Неподтверждённые характеристики не показываются."))
    }


    private fun appCountText(count: Int): String {
        val lastTwo = count % 100
        val last = count % 10
        val word = when {
            lastTwo in 11..14 -> "ПРИЛОЖЕНИЙ"
            last == 1 -> "ПРИЛОЖЕНИЕ"
            last in 2..4 -> "ПРИЛОЖЕНИЯ"
            else -> "ПРИЛОЖЕНИЙ"
        }
        return "$count $word НА ТЕЛЕВИЗОРЕ"
    }

    private fun addSettingsSection(parent: LinearLayout, key: String, title: String): TextView {
        val heading = sectionTitle(title)
        settingsSectionViews[key] = heading
        parent.addView(heading)
        return heading
    }

    private fun renderAppVisibilityRows(parent: LinearLayout) {
        parent.removeAllViews()
        if (apps.isEmpty()) {
            parent.addView(info(if (appsLoaded) "Приложения с поддержкой запуска не найдены." else "Список появится после завершения сканирования приложений."))
            return
        }
        apps.forEach { app ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(14, 8, 14, 8)
                setBackgroundColor(surface)
            }
            row.addView(TextView(this).apply {
                text = app.label
                textSize = 15f
                setTextColor(white)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            val toggle = android.widget.Switch(this).apply {
                text = if (isHidden(app.packageName)) "Скрыто" else "Показывать"
                isChecked = !isHidden(app.packageName)
                setTextColor(secondary)
                setOnCheckedChangeListener { _, checked ->
                    prefs.edit().putBoolean("hidden_" + app.packageName, !checked).apply()
                    text = if (checked) "Показывать" else "Скрыто"
                    refreshAppTiles()
                }
            }
            row.addView(toggle)
            parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(0, 4, 0, 4) })
        }
    }

    private fun addSystemSetting(parent: LinearLayout, label: String, vararg actions: String) {
        val button = Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 15f
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { openSystemSettings(label, actions.toList()) }
        }
        parent.addView(button, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 3, 0, 3) })
    }

    private fun openSystemSettings(label: String, actions: List<String>) {
        for (action in actions) {
            try {
                startActivity(Intent(action))
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // Try the next standard settings screen supported by this firmware.
            } catch (_: SecurityException) {
                // OEM firmware may restrict a particular settings activity.
            } catch (_: Exception) {
                // Keep the launcher usable if an OEM settings activity is unavailable.
            }
        }
        Toast.makeText(this, "Экран «$label» недоступен в прошивке. Открываю общие настройки.", Toast.LENGTH_LONG).show()
        try { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        catch (_: Exception) { Toast.makeText(this, "Общие настройки Android недоступны.", Toast.LENGTH_LONG).show() }
    }

    private fun configureAirPlayBootAutostart(showFeedback: Boolean) {
        val packageName = AIRPLAY_PACKAGE
        runRootCommand(listOf("pm", "path", packageName)) { pathCode, pathOutput ->
            if (pathCode != 0 || !pathOutput.contains("package:")) {
                reportAirPlaySetup(showFeedback, false, "Пакет $packageName не найден. Приёмник не установлен или недоступен.")
                return@runRootCommand
            }
            runRootCommand(listOf("dumpsys", "package", packageName)) { dumpCode, dumpOutput ->
                val hasBootReceiver = dumpOutput.contains("BootReceiver")
                val hasService = dumpOutput.contains("AirPlayService")
                val hasBootPermission = dumpOutput.contains("android.permission.RECEIVE_BOOT_COMPLETED")
                if (dumpCode != 0 || !hasBootReceiver || !hasService || !hasBootPermission) {
                    reportAirPlaySetup(
                        showFeedback,
                        false,
                        "Установленный приёмник не прошёл проверку совместимости. " +
                            "Ожидались BootReceiver, AirPlayService и RECEIVE_BOOT_COMPLETED. " +
                            "Файл приёмника не изменён."
                    )
                    return@runRootCommand
                }
                val command = listOf(
                    "am", "broadcast",
                    "-a", "io.github.jqssun.airplay.SET_SETTING",
                    "-n", "$packageName/.SettingsReceiver",
                    "--es", "key", "boot_auto_start",
                    "--es", "value", "true"
                )
                runRootCommand(command) { setCode, setOutput ->
                    val enabled = setCode == 0 &&
                        setOutput.contains("result=0") &&
                        setOutput.contains("boot_auto_start=true")
                    if (enabled) {
                        prefs.edit().putBoolean("airplay_boot_autostart_configured", true).apply()
                    }
                    val details = if (enabled) {
                        "Совместимость подтверждена: BootReceiver и AirPlayService найдены. " +
                            "Приёмник подтвердил сохранение boot_auto_start=true. " +
                            "При следующем полном включении телевизора Android передаст BOOT_COMPLETED, " +
                            "и приёмник запустит фоновую службу без открытия своего окна."
                    } else {
                        "Не удалось подтвердить включение автозапуска. " +
                            "Ответ команды: ${setOutput.ifBlank { "(пусто)" }}. " +
                            "Приёмник не переустанавливался и его APK не изменялся."
                    }
                    reportAirPlaySetup(showFeedback, enabled, details)
                }
            }
        }
    }

    private fun reportAirPlaySetup(showFeedback: Boolean, success: Boolean, details: String) {
        if (showFeedback || !success) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (showFeedback) {
                    AlertDialog.Builder(this)
                        .setTitle(if (success) "Автозапуск AirPlay включён" else "Не удалось включить автозапуск")
                        .setMessage(details)
                        .setPositiveButton("OK", null)
                        .show()
                } else if (!success) {
                    Toast.makeText(this, "AirPlay: автозапуск не настроен. Откройте настройки Радик.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun openAirPlayReceiver() {
        val intent = packageManager.getLaunchIntentForPackage("io.github.jqssun.airplay")
        if (intent == null) {
            AlertDialog.Builder(this)
                .setTitle("AirPlay Receiver не установлен")
                .setMessage("Для работы AirPlay требуется отдельно установленный совместимый приёмник с пакетом io.github.jqssun.airplay. Радик Launcher 2.0 не содержит и не устанавливает этот APK автоматически.")
                .setPositiveButton("Понятно", null)
                .show()
            return
        }
        try {
            startActivity(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось открыть AirPlay Receiver: ${e.message ?: e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
        }
    }

    private fun diagnoseRootAndDolphin() {
        Toast.makeText(this, "Проверка ROOT…", Toast.LENGTH_LONG).show()
        runRootCommand(listOf("id")) { rootCode, rootOutput ->
            val hasRoot = rootCode == 0 && rootOutput.contains("uid=0")
            runRootCommand(listOf("pm", "list", "packages")) { packageCode, packageOutput ->
                val installed = packageOutput.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("package:") }
                    .map { it.removePrefix("package:").substringBefore("=") }
                    .toList()
                val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                val labelled = packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
                    .filter {
                        it.loadLabel(packageManager).toString().contains("dolphin", ignoreCase = true) ||
                            it.activityInfo.packageName.contains("dolphin", ignoreCase = true)
                    }
                    .map { it.activityInfo.packageName }
                val matches = (installed.filter { it == DOLPHIN_PACKAGE } +
                    labelled.filter { it == DOLPHIN_PACKAGE && it in installed }).distinct()
                val currentHome = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                    ?.activityInfo?.packageName ?: "не определён"
                val details = buildString {
                    appendLine(if (hasRoot) "ROOT: ПОДТВЕРЖДЁН (uid=0)" else "ROOT: НЕ ПОДТВЕРЖДЁН")
                    appendLine("Команда: su 0 id")
                    appendLine("Код завершения: $rootCode")
                    appendLine("Текущий HOME: $currentHome")
                    appendLine()
                    if (packageCode != 0) append("Не удалось получить список установленных пакетов. Код: $packageCode. Ответ: ${packageOutput.take(500)}")
                    else if (matches.isEmpty()) append("Dolphin TV Launcher не найден по точному Package ID com.dolphinos.tv.launcher.")
                    else {
                        appendLine("Найден пакет Dolphin TV Launcher:")
                        matches.forEach { appendLine(it) }
                    }
                    if (!hasRoot) appendLine("\nОтвет su: ${rootOutput.take(700)}")
                }
                AlertDialog.Builder(this)
                    .setTitle("Диагностика ROOT / Dolphin")
                    .setMessage(details)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun confirmDisableDolphin() {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val currentHome = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        if (currentHome != packageName) {
            AlertDialog.Builder(this)
                .setTitle("Сначала выберите Радик Launcher")
                .setMessage("Сейчас HOME: ${currentHome ?: "не выбран"}. Сначала выберите Радик Launcher приложением главного экрана Android. До этого заводской лаунчер отключать нельзя.")
                .setPositiveButton("Открыть настройки HOME") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                    catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }
                .setNegativeButton("Отмена", null).show()
            return
        }

        Toast.makeText(this, "Проверяю ROOT и Dolphin…", Toast.LENGTH_LONG).show()
        runRootCommand(listOf("id")) { rootCode, rootOutput ->
            if (rootCode != 0 || !rootOutput.contains("uid=0")) {
                AlertDialog.Builder(this)
                    .setTitle("ROOT не подтверждён")
                    .setMessage("На этом телевизоре ранее использовалась команда su 0 id. Сейчас она не вернула uid=0.\nКод: $rootCode\nОтвет: $rootOutput")
                    .setPositiveButton("OK", null).show()
                return@runRootCommand
            }
            runRootCommand(listOf("pm", "list", "packages")) { listCode, packageOutput ->
                val installed = packageOutput.lineSequence()
                    .map { it.trim() }
                    .filter { it.startsWith("package:") }
                    .map { it.removePrefix("package:").substringBefore("=") }
                    .toList()
                val labelled = packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_ALL)
                    .filter {
                        it.loadLabel(packageManager).toString().contains("dolphin", ignoreCase = true) ||
                            it.activityInfo.packageName.contains("dolphin", ignoreCase = true)
                    }
                    .map { it.activityInfo.packageName }
                val candidates = (installed.filter { it == DOLPHIN_PACKAGE } +
                    labelled.filter { it == DOLPHIN_PACKAGE && it in installed }).distinct()
                if (listCode != 0 || candidates.size != 1) {
                    val why = if (listCode != 0) {
                        "Не удалось получить список пакетов (код $listCode). Ничего не изменено. Ответ: ${packageOutput.take(500)}"
                    } else if (candidates.isEmpty()) {
                        "Пакет Dolphin не найден. Пришли экран диагностики: возможно, заводской лаунчер имеет другое имя пакета."
                    } else {
                        "Найдено несколько кандидатов:\n${candidates.joinToString("\n")}\nНичего не изменено."
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось определить Dolphin")
                        .setMessage(why)
                        .setPositiveButton("OK", null).show()
                    return@runRootCommand
                }
                val target = candidates.single()
                AlertDialog.Builder(this)
                    .setTitle("Отключить заводской лаунчер?")
                    .setMessage("ROOT подтверждён командой su 0 id. Будет отключён только пакет $target. Радик уже выбран как HOME. Удаления приложения не будет. Продолжить?")
                    .setPositiveButton("Отключить") { _, _ ->
                        // Persist the rollback target before changing package state. If the
                        // Activity is closed while su is running, the restore action remains available.
                        prefs.edit().putString("disabled_delphine_package", target).commit()
                        runRootCommand(listOf("pm", "disable-user", "--user", "0", target)) { code, result ->
                            val ok = code == 0 && result.contains("disabled", ignoreCase = true)
                            AlertDialog.Builder(this)
                                .setTitle(if (ok) "Dolphin отключён" else "Отключение не подтверждено")
                                .setMessage("Пакет: $target\nКоманда: su 0 pm disable-user --user 0 $target\nКод: $code\nОтвет: ${result.ifBlank { "(пусто)" }}")
                                .setPositiveButton("OK", null).show()
                        }
                    }
                    .setNegativeButton("Отмена", null).show()
            }
        }
    }

    private fun confirmRemoveDolphinForUser() {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val currentHome = packageManager.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName
        if (currentHome != packageName) {
            AlertDialog.Builder(this).setTitle("Сначала выберите Радик Launcher")
                .setMessage("Dolphin не будет затронут: сначала назначьте Радик главным экраном Android.")
                .setPositiveButton("Настройки HOME") { _, _ ->
                    try { startActivity(Intent(Settings.ACTION_HOME_SETTINGS)) }
                    catch (_: Exception) { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                }.setNegativeButton("Отмена", null).show()
            return
        }
        runRootCommand(listOf("id")) { rootCode, rootOutput ->
            if (rootCode != 0 || !rootOutput.contains("uid=0")) {
                AlertDialog.Builder(this).setTitle("ROOT не подтверждён")
                    .setMessage("Удаление отменено. su 0 id не подтвердил uid=0.\n" + rootOutput.take(400))
                    .setPositiveButton("OK", null).show()
                return@runRootCommand
            }
            runRootCommand(listOf("pm", "path", DOLPHIN_PACKAGE)) { pathCode, pathOutput ->
                val validPath = pathCode == 0 && pathOutput.contains("package:/system/priv-app/")
                if (!validPath) {
                    AlertDialog.Builder(this).setTitle("Системный APK не подтверждён")
                        .setMessage("Ожидался Dolphin в /system/priv-app. Получено:\n" + pathOutput + "\nНичего не изменено.")
                        .setPositiveButton("OK", null).show()
                    return@runRootCommand
                }
                AlertDialog.Builder(this).setTitle("Удалить Dolphin для пользователя?")
                    .setMessage("Выполнится pm uninstall -k --user 0 " + DOLPHIN_PACKAGE + ".\n\nAPK в /system/priv-app останется нетронутым; ключ -k просит сохранить данные. Радик уже назначен HOME. Восстановление доступно отдельной кнопкой. Продолжить?")
                    .setPositiveButton("Удалить для пользователя") { _, _ ->
                        // Save a recovery target before pm uninstall. The APK remains in
                        // /system, so install-existing is a safe rollback if this screen closes.
                        prefs.edit().putString("removed_delphine_for_user", DOLPHIN_PACKAGE).commit()
                        runRootCommand(listOf("pm", "uninstall", "-k", "--user", "0", DOLPHIN_PACKAGE)) { code, output ->
                            runRootCommand(listOf("pm", "list", "packages", "--user", "0")) { verifyCode, verifyOutput ->
                                val present = verifyOutput.lineSequence().any {
                                    it.trim().removePrefix("package:").substringBefore("=") == DOLPHIN_PACKAGE
                                }
                                val verified = verifyCode == 0
                                val removed = verified && !present
                                if (verified && present) {
                                    prefs.edit().remove("removed_delphine_for_user").commit()
                                }
                                val verification = when {
                                    !verified -> "не удалось проверить список пакетов"
                                    removed -> "пакет отсутствует у пользователя 0"
                                    else -> "пакет всё ещё отображается"
                                }
                                AlertDialog.Builder(this)
                                    .setTitle(if (removed) "Dolphin удалён для пользователя" else "Удаление требует проверки")
                                    .setMessage("Код команды: $code\nОтвет: " + output.ifBlank { "(пусто)" } +
                                        "\nПроверка: $verification\nСистемный APK не удалялся.")
                                    .setPositiveButton("OK", null).show()
                            }
                        }
                    }.setNegativeButton("Отмена", null).show()
            }
        }
    }

    private fun restoreDolphin() {
        val removed = prefs.getString("removed_delphine_for_user", null)
        val disabled = prefs.getString("disabled_delphine_package", null)
        val target = (removed ?: disabled)?.takeIf { it.matches(Regex("[A-Za-z0-9_.]+")) }
        if (target.isNullOrBlank()) {
            Toast.makeText(this, "Нет сохранённого состояния Dolphin для восстановления.", Toast.LENGTH_LONG).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Восстановить Dolphin Launcher?")
            .setMessage(if (removed != null) "Пакет будет повторно зарегистрирован из системного APK и включён для пользователя 0." else "Пакет будет снова включён для пользователя 0.")
            .setPositiveButton("Восстановить") { _, _ ->
                val args = if (removed != null) listOf("pm", "install-existing", "--user", "0", target) else listOf("pm", "enable", "--user", "0", target)
                runRootCommand(args) { installCode, installOutput ->
                    if (installCode != 0) {
                        AlertDialog.Builder(this).setTitle("Восстановление не выполнено")
                            .setMessage("Код: " + installCode + "\nОтвет: " + installOutput)
                            .setPositiveButton("OK", null).show()
                        return@runRootCommand
                    }
                    runRootCommand(listOf("pm", "enable", "--user", "0", target)) { enableCode, enableOutput ->
                        runRootCommand(listOf("pm", "list", "packages", "--user", "0")) { verifyCode, verifyOutput ->
                            val present = verifyOutput.lineSequence().any { it.trim().removePrefix("package:").substringBefore("=") == target }
                            val ok = verifyCode == 0 && present && enableCode == 0
                            if (ok) prefs.edit().remove("removed_delphine_for_user").remove("disabled_delphine_package").apply()
                            AlertDialog.Builder(this).setTitle(if (ok) "Dolphin восстановлен" else "Восстановление требует проверки")
                                .setMessage("Регистрация: " + installOutput + "\nВключение: " + enableOutput + "\nПроверка пакета: " + if (present) "найден" else "не найден")
                                .setPositiveButton("OK", null).show()
                        }
                    }
                }
            }.setNegativeButton("Отмена", null).show()
    }

    // This TV's su implementation accepts "su 0 <command>", not "su -c <command>".
    private fun runRootCommand(arguments: List<String>, callback: (Int, String) -> Unit) {
        Thread {
            var process: Process? = null
            var exitCode = -1
            var output = ""
            try {
                val proc = ProcessBuilder(listOf("su", "0") + arguments)
                    .redirectErrorStream(true).start()
                process = proc
                val buffer = StringBuilder()
                val reader = Thread {
                    try {
                        proc.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { buffer.appendLine(it) }
                        }
                    } catch (_: Exception) { }
                }
                reader.start()
                if (proc.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)) {
                    exitCode = proc.exitValue()
                    reader.join(1000)
                    output = buffer.toString()
                } else {
                    process.destroyForcibly()
                    output = "Тайм-аут ожидания ответа su (15 секунд)."
                }
            } catch (e: Exception) {
                output = "${e.javaClass.simpleName}: ${e.message ?: "ошибка запуска su"}"
                process?.destroy()
            }
            if (!isFinishing && !isDestroyed) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) callback(exitCode, output)
                }
            }
        }.start()
    }

    private fun flat(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = 0f
        }

    private fun focusedTile(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = 0f
            setStroke(4, Color.WHITE)
        }

    private fun tileColor(packageName: String, label: String): Int {
        val name = (packageName + " " + label).lowercase()
        return when {
            "youtube" in name -> Color.rgb(220, 35, 45)
            "netflix" in name -> Color.rgb(180, 0, 25)
            "prime" in name || "amazon" in name -> Color.rgb(0, 112, 190)
            "spotify" in name -> Color.rgb(30, 150, 75)
            "vlc" in name -> Color.rgb(230, 105, 25)
            "kodi" in name -> Color.rgb(0, 105, 170)
            "airplay" in name -> Color.rgb(105, 65, 170)
            "browser" in name || "chrome" in name -> Color.rgb(0, 145, 190)
            "setting" in name || "настрой" in name -> Color.rgb(90, 90, 90)
            "file" in name || "провод" in name -> Color.rgb(185, 125, 0)
            "game" in name || "игр" in name -> Color.rgb(115, 65, 165)
            else -> {
                val palette = intArrayOf(
                    Color.rgb(0, 120, 215), Color.rgb(0, 150, 136),
                    Color.rgb(160, 70, 150), Color.rgb(190, 90, 25),
                    Color.rgb(70, 120, 40), Color.rgb(0, 105, 160),
                    Color.rgb(160, 55, 75), Color.rgb(100, 90, 155)
                )
                palette[(packageName.hashCode().toUInt().toLong() % palette.size).toInt()]
            }
        }
    }

    private fun sectionTitle(value: String) = TextView(this).apply {
        text = value
        textSize = 17f
        setTextColor(white)
        typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
        setPadding(4, 8, 4, 7)
    }

    private fun info(value: String) = TextView(this).apply {
        text = value
        textSize = 12f
        setTextColor(secondary)
        setPadding(10, 7, 10, 10)
    }

    private fun isFavorite(pkg: String) = prefs.getBoolean("fav_$pkg", false)
    private fun isHidden(pkg: String) = prefs.getBoolean("hidden_$pkg", false)

    private fun launch(app: LaunchableApp) {
        val explicitIntent = Intent(Intent.ACTION_MAIN)
            .addCategory(app.launchCategory)
            .setClassName(app.packageName, app.activityName)
        try {
            startActivity(explicitIntent)
        } catch (_: Exception) {
            try {
                val fallback = packageManager.getLaunchIntentForPackage(app.packageName)
                if (fallback != null) startActivity(fallback)
                else Toast.makeText(this, "Не удалось открыть приложение", Toast.LENGTH_SHORT).show()
            } catch (_: Exception) {
                Toast.makeText(this, "Приложение недоступно", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private data class LaunchableApp(
        val packageName: String,
        val label: String,
        val icon: Drawable,
        val activityName: String,
        val launchCategory: String
    )

    @Suppress("DEPRECATION")
    private fun loadLaunchableApps(): List<LaunchableApp> {
        val pm = packageManager
        // Prefer Android TV activities. A generic LAUNCHER query also returns many
        // phone/system activities and needlessly multiplies PackageManager/icon work.
        val intents = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        )
        val found = linkedMapOf<String, LaunchableApp>()
        intents.forEach { intent ->
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL).forEach { info ->
                val activity = info.activityInfo
                val pkg = activity.packageName
                if (pkg != packageName && activity.enabled && activity.exported && activity.applicationInfo.enabled && !found.containsKey(pkg)) {
                    val label = info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                    val category = if (intent.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)) {
                        Intent.CATEGORY_LEANBACK_LAUNCHER
                    } else {
                        Intent.CATEGORY_LAUNCHER
                    }
                    found[pkg] = LaunchableApp(
                        pkg,
                        label,
                        try { info.loadIcon(pm) } catch (_: Exception) { pm.defaultActivityIcon },
                        activity.name,
                        category
                    )
                }
            }
        }
        return found.values.sortedBy { it.label.lowercase() }
    }

    companion object {
        private const val TAB_HOME = 0
        private const val TAB_APPS = 1
        private const val TAB_SETTINGS = 2
        private const val TAB_WEATHER = 3
        private const val TAB_ABOUT = 4
        private const val DOLPHIN_PACKAGE = "com.dolphinos.tv.launcher"
        private const val AIRPLAY_PACKAGE = "io.github.jqssun.airplay"
    }
}
