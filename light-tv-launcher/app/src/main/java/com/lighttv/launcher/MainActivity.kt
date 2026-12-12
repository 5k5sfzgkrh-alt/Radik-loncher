package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.drawable.Drawable
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.StatFs
import android.util.Log
import android.provider.Settings
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.widget.EditText
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    // Radik iOS: opaque iOS-like surfaces, automatic system appearance, Apple-blue focus.
    private val bg get() = RadikMetroTheme.background
    private val surface get() = RadikMetroTheme.surface
    private val focus get() = RadikMetroTheme.blue
    private val accent get() = RadikMetroTheme.blue
    private val white get() = RadikMetroTheme.text
    private val secondary get() = RadikMetroTheme.secondaryText
    private val tileBlue get() = RadikMetroTheme.blue
    private val tileCyan get() = RadikMetroTheme.surfaceAlt
    private val tileGreen get() = RadikMetroTheme.surface
    private val tileOrange get() = RadikMetroTheme.surface
    private val tilePurple get() = RadikMetroTheme.surface
    private val tileTeal get() = RadikMetroTheme.surfaceAlt
    private val tileRed get() = RadikMetroTheme.surfaceAlt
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
    private var weatherCityAction: View? = null
    private var weatherScreenCity: TextView? = null
    private var weatherScreenTemp: TextView? = null
    private var weatherScreenDesc: TextView? = null
    private var weatherSourceLabel: TextView? = null
    private var clockTile: TextView? = null
    private var clockDateTile: TextView? = null
    private var homeGreeting: TextView? = null
    private var remoteInitialFocus: View? = null
    private val uiHandler = Handler(Looper.getMainLooper())
    private val startupStartedAt = SystemClock.elapsedRealtime()
    private var weatherBusy = false
    private var weatherRefreshPending = false
    private var activityResumed = false
    private fun weatherRefreshIntervalMs(): Long =
        prefs.getInt("weather_refresh_minutes", 30).coerceIn(15, 60) * 60_000L
    private val clockTick = object : Runnable {
        override fun run() {
            updateClock()
            uiHandler.postDelayed(this, 60_000L)
        }
    }
    private val weatherTick = object : Runnable {
        override fun run() {
            if (activityResumed && !isFinishing && !isDestroyed) loadWeather()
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
    // Android TV often enters standby instead of shutting down. Return to the launcher
    // home page when the display wakes, without resetting the page when returning from Settings.
    private var screenOnReceiverRegistered = false
    private var packageChangeReceiverRegistered = false
    private val packageRefreshRunnable = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            if (appsLoading) {
                uiHandler.postDelayed(this, 500L)
                return
            }
            appsLoaded = false
            startAppIndexing()
        }
    }
    private val packageChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            uiHandler.removeCallbacks(packageRefreshRunnable)
            uiHandler.postDelayed(packageRefreshRunnable, 800L)
        }
    }
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    updateClock()
                    if (currentTab != TAB_HOME && !isFinishing && !isDestroyed) {
                        currentTab = TAB_HOME
                        render()
                    }
                }
                Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,
                Intent.ACTION_DATE_CHANGED,
                Intent.ACTION_TIME_TICK -> updateClock()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("RadikStartup", "onCreate")
        window.statusBarColor = bg
        window.navigationBarColor = bg
        registerScreenOnReceiver()
        registerPackageChangeReceiver()
        ensureRemoteServiceRunning()
        // Android 14 grants are one-shot. Never re-open consent automatically
        // after denial/failure; the user can retry explicitly from the Remote screen.
        uiHandler.postDelayed({
            // MediaProjection permission is process-scoped and Android 14 requires
            // fresh user consent after the process/service loses its grant. Do not
            // persist a "prompt already attempted" gate: it prevented future cold
            // launches from restoring automatic screen mirroring after denial or
            // process death. This runs once per MainActivity creation, not in a loop.
            if (!isFinishing && !isDestroyed && !RadikControlService.screenCaptureReady) {
                startActivity(Intent(this, RadikControlPairingActivity::class.java).apply {
                    putExtra(RadikControlPairingActivity.EXTRA_AUTO_REQUEST_CAPTURE, true)
                })
            }
        }, 1_800L)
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
        activityResumed = true
        // Do not rebuild the complete view hierarchy on every resume. The screen is
        // already created in onCreate; rebuilding here caused duplicate startup work.
        updateClock()
        uiHandler.post { tabButtons.firstOrNull { it.tag == currentTab }?.requestFocus() }
        uiHandler.removeCallbacks(clockTick)
        uiHandler.postDelayed(clockTick, 60_000L)
        scheduleWeatherRefresh()
        uiHandler.removeCallbacks(initialWeatherLoad)
        uiHandler.postDelayed(initialWeatherLoad, 1_500L)
        if (!prefs.getBoolean("airplay_boot_autostart_configured", false)) {
            uiHandler.removeCallbacks(delayedAirPlaySetup)
            uiHandler.postDelayed(delayedAirPlaySetup, 30_000L)
        }
    }

    /**
     * Start the always-on local remote as soon as the launcher becomes active.
     * The service owns its foreground notification and survives this Activity.
     */
    private fun ensureRemoteServiceRunning() {
        val serviceIntent = Intent(this, RadikControlService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        } catch (e: Exception) {
            Log.e("РадикRemote", "Unable to start remote foreground service", e)
        }
    }

    private fun registerScreenOnReceiver() {
        if (screenOnReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_TICK)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(screenOnReceiver, filter)
        }
        screenOnReceiverRegistered = true
    }

    private fun registerPackageChangeReceiver() {
        if (packageChangeReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(packageChangeReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(packageChangeReceiver, filter)
        }
        packageChangeReceiverRegistered = true
    }

    override fun onDestroy() {
        if (screenOnReceiverRegistered) {
            try { unregisterReceiver(screenOnReceiver) } catch (_: IllegalArgumentException) { }
            screenOnReceiverRegistered = false
        }
        if (packageChangeReceiverRegistered) {
            try { unregisterReceiver(packageChangeReceiver) } catch (_: IllegalArgumentException) { }
            packageChangeReceiverRegistered = false
        }
        uiHandler.removeCallbacks(packageRefreshRunnable)
        super.onDestroy()
    }

    @Deprecated("Use the system back dispatcher on newer Android versions")
    override fun onBackPressed() {
        if (currentTab != TAB_HOME) {
            currentTab = TAB_HOME
            render()
            window.decorView.post {
                // render() creates a new focusable root; return focus to that root
                // instead of calling the unavailable View.focusables extension.
                findViewById<View>(android.R.id.content)?.requestFocus()
            }
            return
        }
        // Keep the launcher alive on TV; BACK from home must not close Radik.
        window.decorView.rootView.findFocus()?.clearFocus()
    }

    override fun onPause() {
        activityResumed = false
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
        Log.i("RadikStartup", "app-index-start +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
        Thread({
            // PackageManager and icon decoding must never compete with input/render work.
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val loaded = try { loadLaunchableApps() } catch (e: Exception) {
                Log.w("RadikStartup", "app-index-failed", e)
                emptyList()
            }
            Log.i("RadikStartup", "app-index-finished count=${loaded.size} +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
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
            renderApps(container, quick)
        }
        appsPageContainer?.let { container ->
            container.removeAllViews()
            val visibleApps = apps.filterNot { isHidden(it.packageName) }
            renderApps(container, visibleApps.take(appsPageLimit))
            if (visibleApps.size > appsPageLimit && currentTab == TAB_APPS) {
                container.addView(metroButton("ЕЩЁ 24 ПРИЛОЖЕНИЯ  →", tilePurple) {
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
        weatherSourceLabel = null
        weatherTile = null
        weatherCityAction = null
        clockTile = null
        clockDateTile = null
        homeGreeting = null
        remoteInitialFocus = null
        settingsSectionViews.clear()
        tabButtons.clear()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(34, 18, 34, 14)
            setBackground(RadikMetroTheme.wallpaper())
            isFocusableInTouchMode = true
        }
        val masthead = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(2, 0, 2, 8)
        }
        masthead.addView(TextView(this).apply {
            text = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(Date()).uppercase(Locale("ru"))
            textSize = 12f
            letterSpacing = 0.08f
            setTextColor(secondary)
        })
        root.addView(masthead)

        // Navigation is intentionally kept on the home screen; no persistent top tab bar.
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
            TAB_REMOTE -> renderRemoteScreen(content)
            TAB_SETTINGS -> {
                content.addView(pageTitle("НАСТРОЙКИ", "УПРАВЛЕНИЕ RADIK И ТЕЛЕВИЗОРОМ"))
                content.addView(TextView(this).apply {
                    text = "Выберите раздел кнопками пульта. Нажмите BACK, чтобы вернуться домой."
                    textSize = 17f
                    setTextColor(secondary)
                    setPadding(8, 2, 8, 16)
                })
                renderSettings(content)
            }
            TAB_WEATHER -> renderWeatherScreen(content)
        }

        setContentView(root)
        root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                root.viewTreeObserver.removeOnPreDrawListener(this)
                Log.i("RadikStartup", "first-frame +${SystemClock.elapsedRealtime() - startupStartedAt}ms")
                root.postOnAnimation { uiHandler.postDelayed({ startAppIndexing() }, 250L) }
                return true
            }
        })
        if (currentTab == TAB_WEATHER) {
            root.post { weatherCityAction?.requestFocus() ?: root.requestFocus() }
        } else if (currentTab == TAB_REMOTE) {
            root.post { remoteInitialFocus?.requestFocus() ?: root.requestFocus() }
        } else {
            root.requestFocus()
        }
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
        if (subtitle.isNotBlank()) addView(TextView(this@MainActivity).apply {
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
        textSize = 15f
        includeFontPadding = false
        minHeight = 0
        setTextColor(white)
        backgroundTintList = null
        isFocusable = true
        isFocusableInTouchMode = false
        val base = if (color == tileBlue || color == focus || color == accent) accent else surface
        background = flat(base)
        stateListAnimator = null
        setPadding(18, 12, 18, 12)
        setOnFocusChangeListener { view, focused ->
            view.background = if (focused) focusedTile(base) else flat(base)
            view.backgroundTintList = null
            view.scaleX = if (focused) 1.035f else 1f
            view.scaleY = if (focused) 1.035f else 1f
            view.elevation = if (focused) 5f else 0f
        }
        setOnClickListener { action() }
    }

        private fun renderHomeScreen(parent: LinearLayout) {
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(4, 8, 4, 10)
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        brand.addView(TextView(this).apply {
            text = "Radik"
            textSize = 34f
            setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.BOLD)
        })
        brand.addView(TextView(this).apply {
            text = "iOS 20  ·  SPATIAL TV"
            textSize = 10f
            letterSpacing = 0.16f
            setTextColor(RadikMetroTheme.cyan)
        })
        val greeting = TextView(this).apply {
            textSize = 16f
            setTextColor(secondary)
        }
        homeGreeting = greeting
        brand.addView(greeting)
        top.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))
        val time = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.END
            setPadding(24, 12, 24, 12)
            background = flat(surface)
            minimumWidth = (280 * resources.displayMetrics.density).toInt()
        }
        val timeText = TextView(this).apply {
            textSize = 72f
            includeFontPadding = false
            setTextColor(white)
            typeface = android.graphics.Typeface.create("sans-serif-light", android.graphics.Typeface.NORMAL)
            letterSpacing = -0.035f
        }
        clockTile = timeText
        val dateText = TextView(this).apply {
            textSize = 15f
            letterSpacing = 0.06f
            setTextColor(secondary)
        }
        clockDateTile = dateText
        time.addView(timeText)
        time.addView(dateText)
        top.addView(time)
        parent.addView(top)

        val weather = metroButton("Погода  ·  загрузка…", tileCyan) {
            currentTab = TAB_WEATHER
            render()
        }.apply {
            textSize = 20f
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
            setPadding(24, 12, 24, 12)
        }
        weatherTile = weather
        parent.addView(weather, LinearLayout.LayoutParams(-1, 126).apply { setMargins(4, 8, 4, 18) })

        parent.addView(sectionTitle("БЫСТРЫЙ ДОСТУП"))
        val primaryGrid = android.widget.GridLayout(this).apply {
            columnCount = 2
            useDefaultMargins = false
        }
        fun addPrimary(label: String, subtitle: String, blue: Boolean = false, action: () -> Unit) {
            val button = metroButton("$label\n$subtitle", if (blue) tileBlue else surface, action).apply {
                textSize = 17f
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                setPadding(20, 14, 16, 14)
                minHeight = 104
            }
            primaryGrid.addView(button, android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = (104 * resources.displayMetrics.density).toInt()
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1, 1f)
                setMargins(4, 4, 4, 4)
            })
        }
        addPrimary("▶  Видео", "Фильмы и приложения", true) { currentTab = TAB_APPS; render() }
        addPrimary("✦  Ася", "Помощник на iPhone") {
            startActivity(Intent(this, RadikControlPairingActivity::class.java))
        }
        addPrimary("▣  Проводник", "Файлы и накопители") {
            startActivity(Intent(this, FileManagerActivity::class.java))
        }
        addPrimary("⌖  Пульт", "Управление ТВ и iPhone") {
            currentTab = TAB_REMOTE
            render()
        }
        parent.addView(primaryGrid)

        val quickActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        quickActions.addView(metroButton("Приложения", surface) { currentTab = TAB_APPS; render() },
            LinearLayout.LayoutParams(0, 52, 1f).apply { setMargins(4, 10, 4, 6) })
        quickActions.addView(metroButton("Настройки", surface) { currentTab = TAB_SETTINGS; render() },
            LinearLayout.LayoutParams(0, 52, 1f).apply { setMargins(4, 8, 4, 4) })
        quickActions.addView(metroButton("Система", surface) {
            startActivity(Intent(this, OptimizationActivity::class.java))
        }, LinearLayout.LayoutParams(0, 52, 1f).apply { setMargins(4, 8, 4, 4) })
        quickActions.addView(metroButton("Терминал", surface) {
            startActivity(Intent(this, TerminalActivity::class.java))
        }, LinearLayout.LayoutParams(0, 52, 1f).apply { setMargins(4, 8, 4, 4) })
        parent.addView(quickActions)

        parent.addView(sectionTitle("ИЗБРАННОЕ"))
        homeAppsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(homeAppsContainer)
        val quick = apps.filter { isFavorite(it.packageName) && !isHidden(it.packageName) }.take(4)
        if (quick.isEmpty() && appsLoaded) {
            homeAppsContainer!!.addView(info("Нет избранных приложений"))
        } else {
            renderApps(homeAppsContainer!!, quick)
        }
        if (!appsLoaded) {
            val loadingInfo = info(if (appsLoading) "Загружаем приложения…" else "Подготавливаем приложения…")
            appsLoadingInfo = loadingInfo
            parent.addView(loadingInfo)
        }
        updateClock()
        updateWeatherTile()
    }

        private fun renderRemoteScreen(parent: LinearLayout) {
        parent.addView(pageTitle("ПУЛЬТ", "УПРАВЛЕНИЕ ТЕЛЕВИЗОРОМ"))
        val status = TextView(this).apply {
            text = remoteStatusText()
            textSize = 16f
            setTextColor(secondary)
            setPadding(6, 4, 6, 12)
        }
        parent.addView(status)
        parent.addView(sectionTitle("НАВИГАЦИЯ"))
        val dpad = android.widget.GridLayout(this).apply {
            columnCount = 3
            useDefaultMargins = false
            alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS
        }
        fun addDpadCell(label: String?, command: String?, row: Int, column: Int, blue: Boolean = false) {
            val view = if (label == null || command == null) View(this) else metroButton(label, if (blue) tileBlue else surface) {
                sendRemoteCommand(command)
            }.apply { textSize = 22f; minHeight = 0 }
            if (label == null) view.isFocusable = false
            if (row == 0 && column == 1) remoteInitialFocus = view
            dpad.addView(view, android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = (76 * resources.displayMetrics.density).toInt()
                rowSpec = android.widget.GridLayout.spec(row)
                columnSpec = android.widget.GridLayout.spec(column, 1f)
                setMargins(5, 5, 5, 5)
            })
        }
        addDpadCell(null, null, 0, 0)
        addDpadCell("▲", "UP", 0, 1)
        addDpadCell(null, null, 0, 2)
        addDpadCell("◀", "LEFT", 1, 0)
        addDpadCell("OK", "OK", 1, 1, true)
        addDpadCell("▶", "RIGHT", 1, 2)
        addDpadCell(null, null, 2, 0)
        addDpadCell("▼", "DOWN", 2, 1)
        addDpadCell(null, null, 2, 2)
        parent.addView(dpad, LinearLayout.LayoutParams(-1, (258 * resources.displayMetrics.density).toInt()).apply {
            setMargins(0, 2, 0, 12)
        })
        parent.addView(sectionTitle("БЫСТРЫЕ КОМАНДЫ"))
        val actions = android.widget.GridLayout(this).apply { columnCount = 3; useDefaultMargins = false }
        val commands = listOf(
            "НАЗАД" to "BACK", "ДОМОЙ" to "HOME", "МЕНЮ" to "MENU",
            "ГРОМКОСТЬ +" to "VOL_UP", "ГРОМКОСТЬ −" to "VOL_DOWN", "ЗВУК" to "MUTE",
            "ВОСПРОИЗВЕДЕНИЕ" to "PLAY_PAUSE", "−10 СЕК" to "SEEK_BACK", "+10 СЕК" to "SEEK_FORWARD",
            "СОН / ПИТАНИЕ" to "POWER"
        )
        commands.forEach { (label, command) ->
            val button = metroButton(label, if (command == "POWER") Color.rgb(170, 45, 55) else surface) {
                sendRemoteCommand(command)
            }.apply { textSize = 14f; minHeight = 0 }
            actions.addView(button, android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = (58 * resources.displayMetrics.density).toInt()
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1, 1f)
                setMargins(4, 4, 4, 4)
            })
        }
        parent.addView(actions)
        parent.addView(metroButton("▣  ПОДКЛЮЧИТЬ IPHONE · QR-КОД", tileBlue) {
            startActivity(Intent(this, RadikControlPairingActivity::class.java))
        }, LinearLayout.LayoutParams(-1, 66).apply { setMargins(4, 14, 4, 8) })
        parent.addView(metroButton("↻  ОБНОВИТЬ СТАТУС", surface) {
            status.text = remoteStatusText()
        }, LinearLayout.LayoutParams(-1, 56).apply { setMargins(4, 4, 4, 8) })
    }

    private fun sendRemoteCommand(command: String) {
        val intent = Intent(this, RadikControlService::class.java).apply {
            action = RadikControlService.ACTION_LOCAL_COMMAND
            putExtra(RadikControlService.EXTRA_LOCAL_COMMAND, command)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent)
            else startService(intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Не удалось передать команду пульту: ${e.message}", Toast.LENGTH_SHORT).show()
            Log.e("РадикRemote", "Local remote command failed: $command", e)
        }
    }

    private fun renderWeatherScreen(parent: LinearLayout) {
        // Weather page intentionally has no duplicate top title; the large forecast panel is its heading.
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
        val cityAction = metroButton("ГОРОД", tileTeal) { chooseWeatherCity() }
        weatherCityAction = cityAction
        actions.addView(cityAction,
            LinearLayout.LayoutParams(0, 58, 1f).apply { setMargins(4, 4, 6, 4) })
        actions.addView(metroButton("ОБНОВИТЬ", tileOrange) {
            prefs.edit().remove("weather_updated").apply(); loadWeather(force = true)
        }, LinearLayout.LayoutParams(0, 58, 1f).apply { setMargins(6, 4, 4, 4) })
        parent.addView(actions)
        weatherSourceLabel = null
        loadWeather()
    }

        private fun addTab(parent: LinearLayout, label: String, tab: Int) {
        val b = Button(this).apply {
            tag = tab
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
            setOnClickListener {
                if (tab == TAB_TERMINAL) startActivity(Intent(this@MainActivity, TerminalActivity::class.java))
                else { currentTab = tab; render() }
            }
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
        // Horizontal pages: DPAD_LEFT/RIGHT moves between pages instead of a long vertical list.
        val pageSize = if (listMode) 10 else 12
        val pages = list.chunked(pageSize)
        val density = resources.displayMetrics.density
        val pageWidth = (resources.displayMetrics.widthPixels - (68 * density)).toInt().coerceAtLeast(480)
        val pager = android.widget.HorizontalScrollView(this).apply {
            isFillViewport = true
            isSmoothScrollingEnabled = true
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        val pageStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pages.forEachIndexed { pageIndex, pageApps ->
            val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 2, 8, 2) }
            val grid = android.widget.GridLayout(this).apply {
                columnCount = if (listMode) 2 else 4
                useDefaultMargins = false
                alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS
            }
            pageApps.forEach { app ->
                val color = tileColor(app.packageName, app.label)
                val iconSize = (if (listMode) 38 else 48) * density
                val frameSize = (if (listMode) 48 else 62) * density
                val tile = LinearLayout(this).apply {
                    orientation = if (listMode) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    gravity = android.view.Gravity.CENTER
                    setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                    background = flat(color)
                    isFocusable = true
                    isClickable = true
                    stateListAnimator = null
                    contentDescription = app.label
                }
                val iconFrame = android.widget.FrameLayout(this).apply {
                    background = flat(color)
                    clipToOutline = false
                }
                val iconView = android.widget.ImageView(this).apply {
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    val drawable = try {
                        app.icon.constantState?.newDrawable(resources)?.mutate() ?: app.icon.mutate()
                    } catch (_: Exception) { packageManager.defaultActivityIcon }
                    setImageDrawable(drawable)
                }
                iconFrame.addView(iconView, android.widget.FrameLayout.LayoutParams(
                    iconSize.toInt(), iconSize.toInt(), android.view.Gravity.CENTER
                ))
                tile.addView(iconFrame, LinearLayout.LayoutParams(frameSize.toInt(), frameSize.toInt()).apply {
                    if (listMode) marginEnd = (12 * density).toInt()
                    else bottomMargin = (7 * density).toInt()
                })
                val label = TextView(this).apply {
                    text = (if (isFavorite(app.packageName)) "★  " else "") + app.label
                    textSize = if (listMode) 15f else 13f
                    gravity = if (listMode) android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START else android.view.Gravity.CENTER
                    setTextColor(white)
                    maxLines = if (listMode) 1 else 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }
                tile.addView(label, LinearLayout.LayoutParams(
                    if (listMode) 0 else -1, -2, if (listMode) 1f else 0f
                ))
                // Focus is visible on both the complete tile and its icon, including on TV remotes.
                tile.setOnFocusChangeListener { view, focused ->
                    view.background = if (focused) focusedTile(color) else flat(color)
                    iconFrame.background = if (focused) focusedTile(color) else flat(color)
                    val scale = if (focused) focusScale() else 1f
                    view.scaleX = scale
                    view.scaleY = scale
                    iconFrame.scaleX = if (focused) 1.04f else 1f
                    iconFrame.scaleY = if (focused) 1.04f else 1f
                    view.elevation = if (focused) 10f else 0f
                }
                tile.setOnClickListener { launch(app) }
                tile.setOnLongClickListener {
                    val favorite = !isFavorite(app.packageName)
                    prefs.edit().putBoolean("fav_" + app.packageName, favorite).apply()
                    Toast.makeText(this@MainActivity, if (favorite) "Добавлено в избранное" else "Удалено из избранного", Toast.LENGTH_SHORT).show()
                    render()
                    true
                }
                grid.addView(tile, android.widget.GridLayout.LayoutParams().apply {
                    width = 0
                    height = if (listMode) (74 * density).toInt() else (132 * density).toInt()
                    columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1, 1f)
                    setMargins(4, 4, 4, 4)
                })
            }
            page.addView(grid, LinearLayout.LayoutParams(-1, -2))
            page.addView(TextView(this).apply {
                text = "СТРАНИЦА " + (pageIndex + 1) + " / " + pages.size + "     ◀  ▶"
                textSize = 10f
                letterSpacing = 0.08f
                setTextColor(secondary)
                setPadding(8, 8, 8, 4)
            })
            pageStrip.addView(page, LinearLayout.LayoutParams(pageWidth, -2))
        }
        pager.addView(pageStrip)
        parent.addView(pager, LinearLayout.LayoutParams(-1, -2))
    }

    private fun styleFocusable(view: View, color: Int) {
        if (view is Button) view.textSize = 17f
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.setOnFocusChangeListener { focusedView, focused ->
            focusedView.background = if (focused) focusedTile(color) else flat(color)
            focusedView.scaleX = if (focused) 1.025f else 1f
            focusedView.scaleY = if (focused) 1.025f else 1f
            focusedView.elevation = if (focused) 8f else 0f
        }
    }

    private fun focusScale(): Float = when (prefs.getString("animation_mode", "metro")) {
        "economy" -> 1f
        "maximum" -> 1.055f
        else -> 1.025f
    }

    private fun updateClock() {
        val now = Date()
        val hour = SimpleDateFormat("H", Locale.getDefault()).format(now).toIntOrNull() ?: 12
        val greeting = when (hour) {
            in 5..10 -> "ДОБРОЕ УТРО"
            in 11..15 -> "ДОБРЫЙ ДЕНЬ"
            in 16..21 -> "ДОБРЫЙ ВЕЧЕР"
            else -> "ДОБРОЙ НОЧИ"
        }
        homeGreeting?.text = when (hour) {
            in 5..10 -> "Доброе утро"
            in 11..15 -> "Добрый день"
            in 16..21 -> "Добрый вечер"
            else -> "Доброй ночи"
        }
        val timePattern = if (prefs.getBoolean("clock_24_hour", true)) "HH:mm" else "h:mm a"
        clockTile?.text = SimpleDateFormat(timePattern, Locale.getDefault()).format(now)
        clockDateTile?.text = SimpleDateFormat("EEEE, d MMMM", Locale("ru")).format(now)
            .uppercase(Locale("ru"))
    }

    private fun updateWeatherTile() {
        val city = prefs.getString("weather_city", "").orEmpty().ifBlank { "Выберите город" }
        val temp = prefs.getString("weather_temp", "—") ?: "—"
        val desc = prefs.getString("weather_desc", "Загружаем прогноз…") ?: "Загружаем прогноз…"
        val normalized = desc.lowercase(Locale("ru"))
        val weatherIcon = when {
            "ясн" in normalized -> "☀"
            "переменная облачность" in normalized -> "⛅"
            "облач" in normalized || "пасмур" in normalized -> "☁"
            "дожд" in normalized || "осад" in normalized -> "🌧"
            "снег" in normalized -> "❄"
            "туман" in normalized -> "≋"
            "гроз" in normalized -> "⛈"
            else -> "◷"
        }
        val cityLine = "$weatherIcon  ${city.uppercase(Locale("ru"))}"
        val forecastLine = "$temp"
        val descriptionLine = desc
        val tileText = SpannableString("$cityLine\n$forecastLine\n$descriptionLine")
        val cityEnd = cityLine.length
        val tempStart = cityEnd + 1
        val tempEnd = tempStart + forecastLine.length
        tileText.setSpan(RelativeSizeSpan(0.72f), 0, cityEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tileText.setSpan(RelativeSizeSpan(2.75f), tempStart, tempEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        tileText.setSpan(RelativeSizeSpan(1.05f), tempEnd + 1, tileText.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        weatherTile?.apply {
            text = tileText
            gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        weatherScreenCity?.text = city.uppercase(Locale("ru"))
        weatherScreenTemp?.text = temp
        weatherScreenDesc?.text = desc
        val source = prefs.getString("weather_source", "Ожидание данных") ?: "Ожидание данных"
        val updatedAt = prefs.getLong("weather_updated", 0L)
        val weatherError = prefs.getString("weather_error", "").orEmpty()
        val status = when {
            weatherBusy -> "загрузка…"
            weatherError.isNotBlank() && updatedAt > 0L -> "ошибка обновления · старые данные"
            weatherError.isNotBlank() -> "нет соединения · повтор через 5 мин"
            updatedAt > 0L -> "обновлено ${SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(updatedAt))}"
            else -> "нет соединения"
        }
        weatherSourceLabel?.text = "Источник: $source · $status · автообновление ${prefs.getInt("weather_refresh_minutes", 30)} мин"
    }

    private fun loadWeather(force: Boolean = false) {
        val city = prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" }
        if (weatherBusy) {
            if (force) weatherRefreshPending = true
            updateWeatherTile()
            return
        }

        val now = System.currentTimeMillis()
        val lastSuccess = prefs.getLong("weather_updated", 0L)
        val cachedCity = prefs.getString("weather_city_resolved", "")
        val lastError = prefs.getString("weather_error", "").orEmpty()
        if (!force && lastError.isBlank() && cachedCity == city &&
            lastSuccess > 0L && now - lastSuccess < weatherRefreshIntervalMs()
        ) {
            updateWeatherTile()
            scheduleWeatherRefresh()
            return
        }

        weatherBusy = true
        prefs.edit().putLong("weather_last_attempt", now).remove("weather_error").apply()
        updateWeatherTile()

        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            var failure: String? = null
            try {
                // Open-Meteo is the sole forecast source: no MCP handshake, extra
                // network round-trips, or long ProjectEOL timeout on this low-RAM TV.
                val cachedLat = prefs.getString("weather_latitude", null)?.toDoubleOrNull()
                val cachedLon = prefs.getString("weather_longitude", null)?.toDoubleOrNull()
                val coordinates = if (prefs.getString("weather_coordinates_city", "") == city &&
                    cachedLat != null && cachedLon != null
                ) Pair(cachedLat, cachedLon) else resolveWeatherCoordinates(city)

                if (prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" } != city) {
                    throw InterruptedException("Город изменён")
                }

                val address = "https://api.open-meteo.com/v1/forecast?latitude=${coordinates.first}" +
                    "&longitude=${coordinates.second}&current=temperature_2m,weather_code&timezone=auto"
                val data = fetchJson(address)
                val current = data.optJSONObject("current")
                    ?: throw IllegalStateException("Сервис погоды не вернул текущие данные")
                if (!current.has("temperature_2m") || !current.has("weather_code")) {
                    throw IllegalStateException("В ответе погоды отсутствует температура или описание")
                }

                val tempValue = current.getDouble("temperature_2m")
                val temp = (if (tempValue >= 0) (tempValue + 0.5).toInt() else (tempValue - 0.5).toInt()).toString() + "°"
                val desc = weatherDescription(current.getInt("weather_code"))
                if (prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" } == city) {
                    prefs.edit()
                        .putString("weather_temp", temp)
                        .putString("weather_desc", desc)
                        .putString("weather_source", "Open-Meteo")
                        .putString("weather_city_resolved", city)
                        .putString("weather_latitude", coordinates.first.toString())
                        .putString("weather_longitude", coordinates.second.toString())
                        .putString("weather_coordinates_city", city)
                        .putLong("weather_updated", System.currentTimeMillis())
                        .remove("weather_error")
                        .apply()
                }
            } catch (e: Exception) {
                if (e !is InterruptedException) {
                    failure = e.message?.take(160)?.ifBlank { "Нет соединения" } ?: "Нет соединения"
                    Log.w("RadikWeather", "Weather refresh failed for $city: $failure", e)
                }
            }

            runOnUiThread {
                weatherBusy = false
                if (isFinishing || isDestroyed) return@runOnUiThread

                val currentCity = prefs.getString("weather_city", "Краснодар").orEmpty().trim().ifBlank { "Краснодар" }
                if (currentCity != city) {
                    prefs.edit()
                        .remove("weather_temp")
                        .remove("weather_desc")
                        .remove("weather_source")
                        .remove("weather_updated")
                        .remove("weather_city_resolved")
                        .remove("weather_latitude")
                        .remove("weather_longitude")
                        .remove("weather_coordinates_city")
                        .remove("weather_error")
                        .apply()
                    loadWeather(force = true)
                    return@runOnUiThread
                }

                if (failure != null) {
                    prefs.edit().putString("weather_error", failure).apply()
                    if (prefs.getString("weather_city_resolved", null) != city) {
                        prefs.edit()
                            .putString("weather_temp", "—")
                            .putString("weather_desc", "Нет соединения")
                            .putString("weather_source", "Open-Meteo")
                            .apply()
                    }
                }
                updateWeatherTile()

                if (weatherRefreshPending) {
                    weatherRefreshPending = false
                    loadWeather(force = true)
                } else {
                    scheduleWeatherRefresh()
                }
            }
        }, "radik-weather").apply {
            isDaemon = true
            start()
        }
    }

    private fun scheduleWeatherRefresh() {
        uiHandler.removeCallbacks(weatherTick)
        if (!activityResumed || isFinishing || isDestroyed) return

        val lastAttempt = prefs.getLong("weather_last_attempt", 0L)
        val lastSuccess = prefs.getLong("weather_updated", 0L)
        val failed = !prefs.getString("weather_error", "").isNullOrBlank()
        val interval = if (failed) 5L * 60L * 1000L else weatherRefreshIntervalMs()
        val anchor = if (failed) lastAttempt else maxOf(lastSuccess, lastAttempt)
        val nextAt = if (anchor > 0L) anchor + interval else System.currentTimeMillis() + interval
        val delay = (nextAt - System.currentTimeMillis()).coerceAtLeast(1_000L)
        uiHandler.postDelayed(weatherTick, delay)
    }

    // Resolve the user-selected city instead of silently using fixed Krasnodar coordinates.
    // Open-Meteo's public geocoding endpoint is used only for place-name lookup; weather
    // values come directly from Open-Meteo to keep refresh predictable and lightweight.
    private fun resolveWeatherCoordinates(city: String): Pair<Double, Double> {
        val encoded = URLEncoder.encode(city, "UTF-8")
        val geocoding = fetchJson(
            "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=10&language=ru&format=json"
        )
        val results = geocoding.optJSONArray("results")
            ?: throw IllegalStateException("Город «$city» не найден")
        if (results.length() == 0) throw IllegalStateException("Город «$city» не найден")
        // Prefer a Russian match for the default Russian city name, otherwise keep
        // the first geocoder result so user-entered international cities still work.
        val place = (0 until results.length())
            .map { results.getJSONObject(it) }
            .firstOrNull { it.optString("country_code").equals("RU", ignoreCase = true) }
            ?: results.getJSONObject(0)
        if (!place.has("latitude") || !place.has("longitude")) {
            throw IllegalStateException("Геокодер не вернул координаты города «$city»")
        }
        return Pair(place.getDouble("latitude"), place.getDouble("longitude"))
    }

    private fun fetchJson(address: String): JSONObject {
        val connection = URL(address).openConnection() as HttpURLConnection
        connection.connectTimeout = 7000
        connection.readTimeout = 7000
        return try {
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("HTTP " + connection.responseCode)
            }
            JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        } finally {
            connection.disconnect()
        }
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
                        .remove("weather_latitude")
                        .remove("weather_longitude")
                        .remove("weather_coordinates_city")
                        .remove("weather_error")
                        .apply()
                    loadWeather(force = true)
                    updateWeatherTile()
                }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun renderSettings(parent: LinearLayout) {
        addSettingsSection(parent, "СОСТОЯНИЕ ТВ", "Память, накопитель и локальный пульт")
        val memoryCard = settingsInfoCard("ПАМЯТЬ И НАКОПИТЕЛЬ", "Получение данных…", tileTeal)
        parent.addView(memoryCard.view, LinearLayout.LayoutParams(-1, 104).apply { setMargins(0, 6, 0, 8) })
        fun refreshDeviceStats() {
            val am = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            val totalRam = mi.totalMem / (1024L * 1024L)
            val freeRam = mi.availMem / (1024L * 1024L)
            val stat = StatFs(filesDir.absolutePath)
            val totalStorage = stat.totalBytes / (1024L * 1024L * 1024L)
            val freeStorage = stat.availableBytes / (1024L * 1024L * 1024L)
            memoryCard.subtitle.text = "RAM свободно $freeRam из $totalRam МБ  ·  Накопитель свободно $freeStorage из $totalStorage ГБ"
        }
        refreshDeviceStats()
        val optimizeRow = settingsActionCard("ОПТИМИЗИРОВАТЬ RADIK", "Освободить неиспользуемые ресурсы самого лаунчера", tileGreen) {
            try {
                onTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
                appsPageLimit = 24
                Toast.makeText(this, "Radik запросил освобождение неиспользуемой памяти", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Оптимизация недоступна: ${e.message}", Toast.LENGTH_LONG).show()
            }
            refreshDeviceStats()
        }
        parent.addView(optimizeRow, LinearLayout.LayoutParams(-1, 88).apply { setMargins(0, 4, 0, 8) })
        val remoteCard = settingsInfoCard("ЛОКАЛЬНЫЙ ВЕБ-ПУЛЬТ", remoteStatusText(), tileBlue)
        parent.addView(remoteCard.view, LinearLayout.LayoutParams(-1, 92).apply { setMargins(0, 4, 0, 8) })
        parent.addView(settingsActionCard("ОБНОВИТЬ СТАТУС ПУЛЬТА", "Проверить IP, порт и состояние сервера", tileBlue) {
            remoteCard.subtitle.text = remoteStatusText()
        }, LinearLayout.LayoutParams(-1, 76).apply { setMargins(0, 2, 0, 8) })
        parent.addView(settingsActionCard("ПЕРЕЗАПУСТИТЬ ВЕБ-ПУЛЬТ", "Перезапуск локального сервиса; QR-токен и протокол сохраняются", tileBlue) {
            try {
                stopService(Intent(this, RadikControlService::class.java))
                uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) ensureRemoteServiceRunning() }, 500L)
                Toast.makeText(this, "Перезапускаю локальный пульт…", Toast.LENGTH_SHORT).show()
                uiHandler.postDelayed({ if (!isFinishing && !isDestroyed) remoteCard.subtitle.text = remoteStatusText() }, 1800L)
            } catch (e: Exception) {
                Toast.makeText(this, "Не удалось перезапустить пульт: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }, LinearLayout.LayoutParams(-1, 76).apply { setMargins(0, 2, 0, 16) })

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
        styleFocusable(animation, accent)
        parent.addView(animation, LinearLayout.LayoutParams(-1, 48).apply { setMargins(0, 4, 0, 8) })
        val timeFormat = Button(this).apply {
            text = "Формат времени: " + if (prefs.getBoolean("clock_24_hour", true)) "24 часа" else "12 часов"
            isAllCaps = false
            textSize = 17f
            setTextColor(white)
            background = flat(surface)
            setOnClickListener {
                val next = !prefs.getBoolean("clock_24_hour", true)
                prefs.edit().putBoolean("clock_24_hour", next).apply()
                text = "Формат времени: " + if (next) "24 часа" else "12 часов"
                updateClock()
            }
        }
        styleFocusable(timeFormat, surface)
        parent.addView(timeFormat, LinearLayout.LayoutParams(-1, 64).apply { setMargins(0, 4, 0, 8) })

        val weather = Button(this).apply {
            text = "Выбрать город погоды"
            isAllCaps = false
            textSize = 17f
            setTextColor(white)
            background = flat(Color.rgb(0, 120, 215))
            setOnClickListener { chooseWeatherCity() }
        }
        styleFocusable(weather, tileBlue)
        parent.addView(weather, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 4, 0, 8) })
        settingsSectionViews["ПОГОДА"] = weather
        val refreshInterval = Button(this).apply {
            text = "Обновление погоды: ${prefs.getInt("weather_refresh_minutes", 30)} мин"
            isAllCaps = false
            textSize = 17f
            setTextColor(white)
            background = flat(surface)
            setOnClickListener {
                val options = intArrayOf(15, 30, 60)
                val current = prefs.getInt("weather_refresh_minutes", 30)
                val next = options[(options.indexOf(current).coerceAtLeast(0) + 1) % options.size]
                prefs.edit().putInt("weather_refresh_minutes", next).apply()
                text = "Обновление погоды: $next мин"
                scheduleWeatherRefresh()
            }
        }
        styleFocusable(refreshInterval, surface)
        parent.addView(refreshInterval, LinearLayout.LayoutParams(-1, 64).apply { setMargins(0, 0, 0, 8) })

        val refresh = Button(this).apply {
            text = "Обновить погоду"
            isAllCaps = false
            textSize = 17f
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { prefs.edit().remove("weather_updated").apply(); loadWeather(force = true) }
        }
        styleFocusable(refresh, surface)
        parent.addView(refresh, LinearLayout.LayoutParams(-1, 48).apply { setMargins(0, 0, 0, 12) })

        addSettingsSection(parent, "ПУЛЬТ", "Пульт и управление")
        parent.addView(settingsActionCard("ОТКРЫТЬ ВСТРОЕННЫЙ ПУЛЬТ", "D-pad, OK, Back, Home, звук и управление видео прямо на ТВ", tileBlue) {
            currentTab = TAB_REMOTE
            render()
        }, LinearLayout.LayoutParams(-1, 88).apply { setMargins(0, 4, 0, 8) })
        val pairRemote = Button(this).apply {
            text = "Подключить iPhone — показать QR-код"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { startActivity(Intent(this@MainActivity, RadikControlPairingActivity::class.java)) }
        }
        styleFocusable(pairRemote, focus)
        parent.addView(pairRemote, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 10) })

        addSettingsSection(parent, "ANDROID", "Система и диагностика")
        val terminal = Button(this).apply {
            text = "⌨  ОТКРЫТЬ ADB SHELL / ТЕРМИНАЛ"
            isAllCaps = false
            textSize = 15f
            setTextColor(white)
            background = flat(tileTeal)
            setOnClickListener { startActivity(Intent(this@MainActivity, TerminalActivity::class.java)) }
        }
        styleFocusable(terminal, tileTeal)
        parent.addView(terminal, LinearLayout.LayoutParams(-1, 58).apply { setMargins(0, 4, 0, 10) })
        addSystemSetting(parent, "Все настройки Android", Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Приложения и разрешения", Settings.ACTION_APPLICATION_SETTINGS, Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS)
        addSystemSetting(parent, "Экран", Settings.ACTION_DISPLAY_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Звук", Settings.ACTION_SOUND_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Параметры разработчика", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Дата и время", Settings.ACTION_DATE_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Язык и ввод", Settings.ACTION_LOCALE_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "Клавиатура Радик — скрытый ввод с iPhone", Settings.ACTION_INPUT_METHOD_SETTINGS, Settings.ACTION_SETTINGS)
        addSystemSetting(parent, "О телевизоре", Settings.ACTION_DEVICE_INFO_SETTINGS, Settings.ACTION_SETTINGS)

        addSettingsSection(parent, "DOLPHIN", "Заводской Dolphin TV Launcher")
        val rootCheck = Button(this).apply {
            text = "Проверить ROOT и найти Dolphin"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { diagnoseRootAndDolphin() }
        }
        styleFocusable(rootCheck, surface)
        parent.addView(rootCheck, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 4, 0, 6) })

        val disableStock = Button(this).apply {
            text = "Отключить Dolphin Launcher (ROOT)"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { confirmDisableDolphin() }
        }
        styleFocusable(disableStock, focus)
        parent.addView(disableStock, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 6, 0, 6) })
        val enableStock = Button(this).apply {
            text = "Восстановить Dolphin Launcher"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener { restoreDolphin() }
        }
        styleFocusable(enableStock, surface)
        parent.addView(enableStock, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 0, 0, 10) })

        addSettingsSection(parent, "AIRPLAY", "Сеть и подключения")
        addSystemSetting(parent, "Сеть и Wi-Fi", Settings.ACTION_WIFI_SETTINGS, Settings.ACTION_WIRELESS_SETTINGS)
        addSystemSetting(parent, "Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS, Settings.ACTION_SETTINGS)
        addSettingsSection(parent, "AIRPLAY_RECEIVER", "AirPlay с iPhone")
        val airplayAutoStart = Button(this).apply {
            text = "Проверить и включить автозапуск AirPlay (ROOT)"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { configureAirPlayBootAutostart(showFeedback = true) }
        }
        styleFocusable(airplayAutoStart, focus)
        parent.addView(airplayAutoStart, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 6) })
        val airplay = Button(this).apply {
            text = "Запустить AirPlay Receiver"
            isAllCaps = false
            setTextColor(white)
            background = flat(focus)
            setOnClickListener { openAirPlayReceiver() }
        }
        styleFocusable(airplay, focus)
        parent.addView(airplay, LinearLayout.LayoutParams(-1, 54).apply { setMargins(0, 4, 0, 10) })

        addSettingsSection(parent, "ПРИЛОЖЕНИЯ", "Видимость приложений")
        settingsAppsContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        parent.addView(settingsAppsContainer)
        renderAppVisibilityRows(settingsAppsContainer!!)
        parent.addView(settingsActionCard("ГЛАВНЫЙ ЭКРАН ANDROID", "Выбор домашнего лаунчера системы", focus) {
            openSystemSettings("Главный экран Android", listOf(Settings.ACTION_HOME_SETTINGS, Settings.ACTION_SETTINGS))
        }, LinearLayout.LayoutParams(-1, 82).apply { setMargins(0, 14, 0, 8) })

        addSettingsSection(parent, "ОПТИМИЗАЦИЯ", "Оптимизация и замена приложений")
        val optimizeButton = Button(this).apply {
            text = "ПРОВЕРИТЬ ПРИЛОЖЕНИЯ И ЗАВИСИМОСТИ"
            isAllCaps = false
            setTextColor(white)
            background = flat(tileTeal)
            setOnClickListener { startActivity(Intent(this@MainActivity, OptimizationActivity::class.java)) }
        }
        styleFocusable(optimizeButton, tileTeal)
        parent.addView(optimizeButton, LinearLayout.LayoutParams(-1, 56).apply { setMargins(0, 4, 0, 8) })

        val zramStatus = Button(this).apply {
            text = "ПРОВЕРИТЬ СОСТОЯНИЕ ZRAM"
            isAllCaps = false
            setTextColor(white)
            background = flat(surface)
            setOnClickListener {
                isEnabled = false
                text = "ПРОВЕРЯЮ ZRAM…"
                Thread({
                    val result = RadikZramManager.readStatus() ?: "Не удалось получить данные. Проверь root-доступ."
                    runOnUiThread {
                        isEnabled = true
                        text = "ПРОВЕРИТЬ СОСТОЯНИЕ ZRAM"
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle("Состояние ZRAM")
                            .setMessage(result)
                            .setPositiveButton("ОК", null)
                            .show()
                    }
                }, "radik-zram-status").start()
            }
        }
        styleFocusable(zramStatus, surface)
        parent.addView(zramStatus, LinearLayout.LayoutParams(-1, 50).apply { setMargins(0, 2, 0, 8) })

        addSettingsSection(parent, "О RADIK", "О Radik")
        parent.addView(info("Radik iOS 20 Spatial  ·  com.radik.ios.tv\nВерсия 1.0 Spatial"))
    }


    private data class SettingsInfoCard(val view: LinearLayout, val subtitle: TextView)

    private fun settingsInfoCard(title: String, subtitle: String, color: Int): SettingsInfoCard {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(24, 12, 24, 12)
            background = flat(color)
            isFocusable = false
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 21f
            setTextColor(white)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        val detail = TextView(this).apply {
            text = subtitle
            textSize = 16f
            setTextColor(secondary)
            setPadding(0, 4, 0, 0)
        }
        card.addView(detail)
        return SettingsInfoCard(card, detail)
    }

    private fun settingsActionCard(title: String, subtitle: String, color: Int, action: () -> Unit): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(24, 12, 24, 12)
            setBackgroundResource(R.drawable.bg_settings_focus)
            isFocusable = true
            isFocusableInTouchMode = false
            isClickable = true
            setOnClickListener { action() }
            setOnFocusChangeListener { view, focused ->
                view.scaleX = if (focused) 1.035f else 1f
                view.scaleY = if (focused) 1.035f else 1f
                view.elevation = if (focused) 10f else 0f
            }
        }
        card.addView(TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(white)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = subtitle
            textSize = 16f
            setTextColor(secondary)
            setPadding(0, 4, 0, 0)
        })
        return card
    }

    private fun remoteStatusText(): String {
        val url = RadikControlService.serverUrl
        val address = url.removePrefix("http://").substringBefore("/").takeIf { it.isNotBlank() }
            ?: "ожидание IP"
        val port = address.substringAfterLast(":", "8767")
        val ip = address.substringBeforeLast(":", address)
        val state = if (RadikControlService.serverReady) "РАБОТАЕТ" else "ЗАПУСК / НЕТ СВЯЗИ"
        return "$state  ·  $ip:$port"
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
        val heading = sectionTitle(title).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(8, 12, 8, 10)
            setOnFocusChangeListener { view, focused ->
                view.setBackgroundColor(if (focused) Color.rgb(48, 48, 48) else Color.TRANSPARENT)
                setTextColor(if (focused) white else secondary)
            }
        }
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
            textSize = 22f
            minHeight = 76
            setTextColor(white)
            background = flat(surface)
            setPadding(22, 10, 22, 10)
            setOnClickListener { openSystemSettings(label, actions.toList()) }
        }
        styleFocusable(button, surface)
        parent.addView(button, LinearLayout.LayoutParams(-1, 76).apply { setMargins(0, 5, 0, 5) })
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
                .setMessage("Для работы AirPlay требуется отдельно установленный совместимый приёмник с пакетом io.github.jqssun.airplay. Radik iOS 2.0 не содержит и не устанавливает этот APK автоматически.")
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
                .setTitle("Сначала выберите Radik iOS")
                .setMessage("Сейчас HOME: ${currentHome ?: "не выбран"}. Сначала выберите Radik iOS приложением главного экрана Android. До этого заводской лаунчер отключать нельзя.")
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
            AlertDialog.Builder(this).setTitle("Сначала выберите Radik iOS")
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
            cornerRadius = 24f * resources.displayMetrics.density
            setStroke((1 * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.argb(68, 255, 255, 255))
        }

    private fun focusedTile(color: Int): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(if (color == accent || color == tileBlue) Color.argb(165, 10, 132, 255) else color)
            cornerRadius = 24f * resources.displayMetrics.density
            setStroke((3 * resources.displayMetrics.density).toInt().coerceAtLeast(3), Color.WHITE)
        }

    private fun tileColor(packageName: String, label: String): Int {
        return surface
    }

    private fun legacyTileColor(packageName: String, label: String): Int {
        val name = (packageName + " " + label).lowercase()
        return when {
            "youtube" in name -> Color.rgb(229, 20, 0)
            "netflix" in name -> Color.rgb(190, 0, 25)
            "prime" in name || "amazon" in name -> Color.rgb(0, 80, 239)
            "spotify" in name -> Color.rgb(96, 169, 23)
            "vlc" in name -> Color.rgb(250, 104, 0)
            "kodi" in name -> Color.rgb(27, 161, 226)
            "airplay" in name -> Color.rgb(170, 0, 255)
            "browser" in name || "chrome" in name -> Color.rgb(0, 171, 169)
            "setting" in name || "настрой" in name -> Color.rgb(80, 80, 80)
            "file" in name || "провод" in name -> Color.rgb(240, 163, 10)
            "game" in name || "игр" in name -> Color.rgb(170, 0, 255)
            else -> {
                val palette = intArrayOf(
                    Color.rgb(0, 80, 239), Color.rgb(0, 171, 169),
                    Color.rgb(170, 0, 255), Color.rgb(250, 104, 0),
                    Color.rgb(96, 169, 23), Color.rgb(27, 161, 226),
                    Color.rgb(229, 20, 0), Color.rgb(240, 163, 10)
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
        // Built-in file manager is a separate app tile in Radiq as well.
        found["$packageName.FileManagerActivity"] = LaunchableApp(
            packageName,
            "Проводник Радик",
            getDrawable(R.drawable.ic_file_manager)!!,
            FileManagerActivity::class.java.name,
            Intent.CATEGORY_LEANBACK_LAUNCHER
        )
        return found.values.sortedBy { it.label.lowercase() }
    }

    companion object {
        private const val TAB_HOME = 0
        private const val TAB_APPS = 1
        private const val TAB_REMOTE = 2
        private const val TAB_SETTINGS = 3
        private const val TAB_WEATHER = 4
        private const val TAB_TERMINAL = 5
        private const val DOLPHIN_PACKAGE = "com.dolphinos.tv.launcher"
        private const val AIRPLAY_PACKAGE = "io.github.jqssun.airplay"
    }
}
