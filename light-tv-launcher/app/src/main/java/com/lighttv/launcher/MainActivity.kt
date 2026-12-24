package com.lighttv.launcher

import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var apps: List<AppInfo>
    private lateinit var mainAdapter: AppAdapter
    private lateinit var libAdapter: AppAdapter
    private lateinit var library: View
    private lateinit var control: View
    private lateinit var island: TextView
    private lateinit var ram: TextView
    private lateinit var storage: TextView
    private lateinit var homeRoot: View
    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var weatherSummary: TextView
    private lateinit var weatherController: RadikTimeWeatherAccentController
    private val metricsHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val metricsRefresh = object : Runnable {
        override fun run() {
            if (!isFinishing) {
                stats()
                metricsHandler.postDelayed(this, 4_000L)
            }
        }
    }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.decorView.post { RadikSystemPointer.apply(this) }
        homeRoot = findViewById(R.id.homeRoot)
        library = findViewById(R.id.overlayAppLibrary)
        control = findViewById(R.id.overlayControlCenter)
        island = findViewById(R.id.tvIslandStatus)
        ram = findViewById(R.id.tvRamWidgetSub)
        storage = findViewById(R.id.tvStorageWidgetSub)
        clockText = findViewById(R.id.tvHomeClock)
        dateText = findViewById(R.id.tvHomeDate)
        weatherSummary = findViewById(R.id.tvWeatherSummary)
        weatherController = RadikTimeWeatherAccentController(
            context = this,
            timeView = clockText,
            dateView = dateText,
            weatherView = weatherSummary,
            rootContainer = homeRoot,
            bottomBarView = findViewById(R.id.weatherInfoCard),
            onAccentApplied = { accentColor, wallpaper -> applyTheme(accentColor, wallpaper) }
        )

        apps = loadApps()
        val main = findViewById<RecyclerView>(R.id.rvMainApps)
        main.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        mainAdapter = AppAdapter(apps, { launch(it) }) { weatherController.getAccentColor() }
        main.adapter = mainAdapter
        main.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                RadikSystemPointer.apply(view, this@MainActivity)
            }
            override fun onChildViewDetachedFromWindow(view: View) = Unit
        })

        setupLibrary()
        setupButtons()
        setupControl()
        stats()
    }

    override fun onStart() {
        super.onStart()
        weatherController.onStart()
        // The boot receiver is a background-start fallback. Starting again while the
        // launcher is visible gives Android a foreground-eligible start path on TV boot.
        ensureRemoteServiceRunning()
        metricsHandler.removeCallbacks(metricsRefresh)
        metricsHandler.post(metricsRefresh)
    }

    private fun ensureRemoteServiceRunning() {
        try {
            val serviceIntent = Intent(this, RadikControlService::class.java)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
            android.util.Log.i("RadikControl", "Remote service requested from visible launcher")
        } catch (error: Exception) {
            android.util.Log.e("RadikControl", "Could not start remote service from launcher", error)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::weatherController.isInitialized) weatherController.applyThemeNow()
    }

    override fun onStop() {
        weatherController.onStop()
        metricsHandler.removeCallbacks(metricsRefresh)
        super.onStop()
    }

    override fun onDestroy() {
        weatherController.onDestroy()
        metricsHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun loadApps(): List<AppInfo> {
        val map = LinkedHashMap<String, AppInfo>()
        val pm = packageManager
        listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        ).forEach { query ->
            pm.queryIntentActivities(query, PackageManager.MATCH_ALL).forEach { result ->
                val packageName = result.activityInfo.packageName
                if (packageName != this.packageName && !map.containsKey(packageName)) {
                    map[packageName] = AppInfo(
                        result.loadLabel(pm).toString(),
                        packageName,
                        result.loadIcon(pm)
                    )
                }
            }
        }
        return map.values.sortedWith(
            compareBy<AppInfo> { app ->
                val key = (app.label + " " + app.packageName).lowercase(Locale.ROOT)
                when {
                    "vkvideo" in key || "vk video" in key || ("видео" in key && "vk" in key) -> 0
                    "kinopoisk" in key || "кинопоиск" in key -> 1
                    "v2ray" in key -> 2
                    else -> 3
                }
            }.thenBy { it.label.lowercase(Locale.ROOT) }
        )
    }

    private fun launch(app: AppInfo) {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(app.packageName)
            ?: packageManager.getLaunchIntentForPackage(app.packageName)
        if (intent != null) startActivity(intent) else toast("Не удалось открыть ${app.label}")
    }

    private fun setupLibrary() {
        val recycler = findViewById<RecyclerView>(R.id.rvAllAppsGrid)
        recycler.layoutManager = GridLayoutManager(this, 6)
        libAdapter = AppAdapter(apps, {
            library.visibility = View.GONE
            launch(it)
        }) { weatherController.getAccentColor() }
        recycler.adapter = libAdapter
        recycler.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                RadikSystemPointer.apply(view, this@MainActivity)
            }
            override fun onChildViewDetachedFromWindow(view: View) = Unit
        })
        findViewById<EditText>(R.id.etLibrarySearch).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val query = s?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
                libAdapter.updateList(
                    if (query.isEmpty()) apps else apps.filter {
                        it.label.lowercase(Locale.ROOT).contains(query)
                    }
                )
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        findViewById<View>(R.id.btnCloseLibrary).setOnClickListener {
            library.visibility = View.GONE
        }
    }

    private fun size(bytes: Long): String = when {
        bytes < 1024 -> "$bytes Б"
        bytes < 1_048_576 -> String.format(Locale.US, "%.1f КБ", bytes / 1024.0)
        bytes < 1_073_741_824 -> String.format(Locale.US, "%.1f МБ", bytes / 1_048_576.0)
        else -> String.format(Locale.US, "%.2f ГБ", bytes / 1_073_741_824.0)
    }

    private fun stats() {
        val memory = ActivityManager.MemoryInfo()
        (getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        val free = memory.availMem / 1_048_576
        val total = memory.totalMem / 1_048_576
        island.text = "Radik"
        ram.text = "Свободно $free / $total МБ"
        val ramUsedPercent = if (total > 0) (((total - free).toDouble() / total) * 100).toInt().coerceIn(0, 100) else 0
        findViewById<android.widget.ProgressBar>(R.id.pbRam).progress = ramUsedPercent
        try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            storage.text = "Свободно ${size(stat.availableBytes)} из ${size(stat.totalBytes)}"
            val storageUsedPercent = if (stat.totalBytes > 0L) (((stat.totalBytes - stat.availableBytes).toDouble() / stat.totalBytes) * 100).toInt().coerceIn(0, 100) else 0
            findViewById<android.widget.ProgressBar>(R.id.pbStorage).progress = storageUsedPercent
        } catch (_: Exception) {
            // Storage details are optional; the launcher remains usable without them.
        }
    }

    private fun setupControl() {
        findViewById<View>(R.id.ccBtnWifi).setOnClickListener {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }
        findViewById<View>(R.id.ccBtnBluetooth).setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }
        findViewById<View>(R.id.ccBtnDisplay).setOnClickListener {
            startActivity(Intent(this, RadikSettingsActivity::class.java))
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }
        findViewById<View>(R.id.ccBtnAccent).setOnClickListener { chooseAccent() }
        findViewById<View>(R.id.ccBtnWallpaper).setOnClickListener { chooseWallpaper() }
        findViewById<View>(R.id.ccBtnTheme).setOnClickListener { chooseTheme() }
        findViewById<View>(R.id.ccBtnWeatherLocation).setOnClickListener { editWeatherLocation() }
        findViewById<View>(R.id.ccBtnClose).setOnClickListener {
            control.visibility = View.GONE
            findViewById<View>(R.id.btnControlCenter).requestFocus()
        }
    }

    private fun openRadikBrowser() {
        startActivity(Intent(this, RadikBrowserActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun openTvFiles() {
        startActivity(Intent(this, RadikTvFilesActivity::class.java))
        overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnRemotePill).setOnClickListener {
            startActivity(Intent(this, RadikControlPairingActivity::class.java))
        }
        findViewById<View>(R.id.btnTerminalPill).setOnClickListener {
            startActivity(Intent(this, TerminalActivity::class.java))
        }
        findViewById<View>(R.id.btnScreenOffPill).setOnClickListener {
            try {
                val intent = Intent(this, RadikControlService::class.java).apply {
                    action = RadikControlService.ACTION_LOCAL_COMMAND
                    putExtra(RadikControlService.EXTRA_LOCAL_COMMAND, "POWER")
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                toast("Экран выключается. Повторное нажатие кнопки питания на пульте Radik вернёт изображение.")
            } catch (e: Exception) {
                toast("Не удалось выключить экран: ${e.message ?: "ошибка"}")
            }
        }
        val openLibrary = {
            library.visibility = View.VISIBLE
            findViewById<View>(R.id.btnCloseLibrary).requestFocus()
        }
        findViewById<View>(R.id.btnFilesPill).setOnClickListener { openTvFiles() }
        findViewById<View>(R.id.widgetBrowserCard).setOnClickListener { openRadikBrowser() }
        findViewById<View>(R.id.widgetFilesCard).setOnClickListener { openTvFiles() }
        findViewById<View>(R.id.btnSearchPill).setOnClickListener { openLibrary() }
        // One-tap entry: open the TV settings screen directly, without the
        // intermediate Control Center overlay.
        findViewById<View>(R.id.btnControlCenter).setOnClickListener {
            try {
                startActivity(Intent(this, RadikSettingsActivity::class.java))
                overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            } catch (e: Exception) {
                toast("Не удалось открыть настройки: ${e.message ?: "ошибка запуска"}")
            }
        }
        findViewById<View>(R.id.widgetBoostCard).setOnClickListener {
            stats()
            toast("Память обновлена")
        }
        listOf(
            R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill, R.id.btnTerminalPill, R.id.btnScreenOffPill,
            R.id.btnControlCenter, R.id.widgetFilesCard, R.id.widgetBoostCard, R.id.widgetBrowserCard
        ).forEach { id ->
            val view = findViewById<View>(id)
            view.setOnFocusChangeListener { focused, hasFocus ->
                focused.foreground = if (hasFocus) RadikMetroTheme.focusOutline(this, weatherController.getAccentColor()) else null
            }
        }
    }

    private fun applyHomeTextPalette(view: View) {
        val primary = RadikThemeManager.primaryText(this)
        val secondary = RadikThemeManager.secondaryText(this)
        if (view is TextView) {
            view.setTextColor(when (view.id) {
                R.id.tvHomeDate, R.id.tvStorageWidgetSub, R.id.tvRamWidgetSub -> secondary
                R.id.tvIslandStatus -> RadikThemeManager.accent(this)
                R.id.tvWeatherSummary -> RadikThemeManager.weatherText(this)
                else -> primary
            })
        }
        if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) applyHomeTextPalette(view.getChildAt(index))
        }
    }
    private fun applyTheme(accentColor: Int, wallpaper: RadikWallpaperPreset) {
        homeRoot.background = if (RadikThemeManager.current(this) == RadikThemeManager.Style.CLASSIC) {
            wallpaper.toGradientDrawable()
        } else {
            RadikThemeManager.wallpaper(this)
        }
        findViewById<View>(R.id.weatherInfoCard).background = RadikThemeManager.surface(this)
        val themeStyle = RadikThemeManager.current(this)
        val themedIds = listOf(
            R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill, R.id.btnTerminalPill,
            R.id.btnControlCenter, R.id.widgetFilesCard, R.id.widgetBoostCard, R.id.widgetBrowserCard
        )
        themedIds.forEach { id ->
            val view = findViewById<View>(id)
            view.background = if (id in setOf(
                R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill, R.id.btnTerminalPill, R.id.btnControlCenter
            )) RadikThemeManager.buttonSurface(this, view.hasFocus())
            else RadikThemeManager.surface(this, view.hasFocus())
        }
        (control as? android.view.ViewGroup)?.let { group ->
            if (group.childCount > 0) group.getChildAt(0).background =
                if (themeStyle == RadikThemeManager.Style.CLASSIC) getDrawable(R.drawable.bg_modal_glass)
                else RadikThemeManager.surface(this)
        }
        (library as? android.view.ViewGroup)?.let { group ->
            if (group.childCount > 0) group.getChildAt(0).background =
                if (themeStyle == RadikThemeManager.Style.CLASSIC) getDrawable(R.drawable.bg_modal_glass)
                else RadikThemeManager.surface(this)
        }
        island.setTextColor(accentColor)
        weatherSummary.setTextColor(RadikThemeManager.weatherText(this))
        clockText.setTextColor(RadikThemeManager.primaryText(this))
        dateText.setTextColor(RadikThemeManager.secondaryText(this))
        ram.setTextColor(RadikThemeManager.secondaryText(this))
        storage.setTextColor(RadikThemeManager.secondaryText(this))
        applyHomeTextPalette(homeRoot)
        clockText.setShadowLayer(8f, 0f, 2f, android.graphics.Color.parseColor("#AA000000"))
        weatherSummary.setShadowLayer(6f, 0f, 2f, android.graphics.Color.parseColor("#AA000000"))
        mainAdapter.notifyDataSetChanged()
        if (::libAdapter.isInitialized) libAdapter.notifyDataSetChanged()
        listOf(
            R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill, R.id.btnTerminalPill,
            R.id.btnControlCenter, R.id.widgetFilesCard, R.id.widgetBoostCard
        ).forEach { id ->
            val view = findViewById<View>(id)
            if (view.hasFocus()) view.foreground = RadikMetroTheme.focusOutline(this, accentColor)
        }
    }

    private fun chooseAccent() {
        val presets = RadikAccentPresets.items
        val labels = (presets.map { it.first } + "Свой HEX…").toTypedArray()
        AlertDialog.Builder(this).setTitle("Акцентный цвет")
            .setItems(labels) { _, which ->
                if (which == presets.size) {
                    val input = EditText(this).apply {
                        hint = "#3B82F6"
                        setSingleLine(true)
                        inputType = android.text.InputType.TYPE_CLASS_TEXT
                        setText(RadikAccentPresets.toHexString(weatherController.getAccentColor()))
                    }
                    AlertDialog.Builder(this).setTitle("Свой цвет HEX").setView(input)
                        .setPositiveButton("Применить") { _, _ ->
                            if (!weatherController.setAccentHex(input.text.toString())) {
                                toast("Неверный HEX. Пример: #3B82F6")
                            }
                        }.setNegativeButton("Отмена", null).show()
                } else weatherController.setAccentColor(presets[which].second)
            }.show()
    }

    private fun chooseTheme() {
        val styles = RadikThemeManager.Style.entries
        val selected = styles.indexOf(RadikThemeManager.current(this)).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("Дизайн Radik")
            .setSingleChoiceItems(styles.map { it.title }.toTypedArray(), selected) { dialog, which ->
                RadikThemeManager.set(this, styles[which].id)
                weatherController.applyThemeNow()
                mainAdapter.notifyDataSetChanged()
                if (::libAdapter.isInitialized) libAdapter.notifyDataSetChanged()
                dialog.dismiss()
                toast("Дизайн изменён: ${styles[which].title}")
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun chooseWallpaper() {
        val presets = RadikWallpaperPreset.entries
        AlertDialog.Builder(this).setTitle("Обои главного экрана")
            .setItems(presets.map { it.labelRu }.toTypedArray()) { _, which ->
                weatherController.setWallpaperPreset(presets[which])
            }.show()
    }

    private fun editWeatherLocation() {
        val current = weatherController.getWeatherConfig()
        val name = EditText(this).apply {
            hint = "Город / название"
            setSingleLine(true)
            setText(current.cityName)
        }
        val latitude = EditText(this).apply {
            hint = "Широта (например, 45.0355)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            setText(current.latitude.toString())
        }
        val longitude = EditText(this).apply {
            hint = "Долгота (например, 38.9753)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            setText(current.longitude.toString())
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(name)
            addView(latitude)
            addView(longitude)
        }
        AlertDialog.Builder(this).setTitle("Город и координаты погоды").setView(panel)
            .setPositiveButton("Сохранить") { _, _ ->
                if (!weatherController.saveWeatherConfigAndRefresh(
                    name.text.toString(), latitude.text.toString(), longitude.text.toString()
                )) toast("Проверь город и координаты")
            }.setNegativeButton("Отмена", null).show()
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            library.visibility == View.VISIBLE -> library.visibility = View.GONE
            control.visibility == View.VISIBLE -> control.visibility = View.GONE
            else -> super.onBackPressed()
        }
    }

}
