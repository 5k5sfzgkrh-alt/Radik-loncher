package com.lighttv.launcher

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var apps: List<AppInfo>
    private lateinit var mainAdapter: AppAdapter
    private lateinit var libAdapter: AppAdapter
    private lateinit var files: FileAdapter
    private lateinit var explorer: View
    private lateinit var library: View
    private lateinit var control: View
    private lateinit var island: TextView
    private lateinit var ram: TextView
    private lateinit var storage: TextView
    private lateinit var path: TextView
    private lateinit var empty: TextView
    private lateinit var storageInfo: TextView
    private lateinit var grant: View
    private lateinit var homeRoot: View
    private lateinit var clockText: TextView
    private lateinit var dateText: TextView
    private lateinit var weatherIcon: TextView
    private lateinit var weatherTemp: TextView
    private lateinit var weatherStatus: TextView
    private lateinit var weatherLocation: TextView

    private var dir = Environment.getExternalStorageDirectory()
    private val clockHandler = Handler(Looper.getMainLooper())
    private val weatherExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RadikWeather").apply { isDaemon = true }
    }
    private val prefs by lazy { getSharedPreferences(PREFS, Context.MODE_PRIVATE) }

    private val clockRunnable = object : Runnable {
        override fun run() {
            val now = LocalDateTime.now()
            clockText.text = now.format(DateTimeFormatter.ofPattern("HH:mm", Locale.getDefault()))
            dateText.text = now.format(DateTimeFormatter.ofPattern("EEEE, d MMMM", Locale("ru")))
            clockHandler.postDelayed(this, 30_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        homeRoot = findViewById(R.id.homeRoot)
        explorer = findViewById(R.id.overlayFileExplorer)
        library = findViewById(R.id.overlayAppLibrary)
        control = findViewById(R.id.overlayControlCenter)
        island = findViewById(R.id.tvIslandStatus)
        ram = findViewById(R.id.tvRamWidgetSub)
        storage = findViewById(R.id.tvStorageWidgetSub)
        clockText = findViewById(R.id.tvHomeClock)
        dateText = findViewById(R.id.tvHomeDate)
        weatherIcon = findViewById(R.id.tvWeatherIcon)
        weatherTemp = findViewById(R.id.tvWeatherTemp)
        weatherStatus = findViewById(R.id.tvWeatherStatus)
        weatherLocation = findViewById(R.id.tvWeatherLocation)

        apps = loadApps()
        val main = findViewById<RecyclerView>(R.id.rvMainApps)
        main.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        mainAdapter = AppAdapter(apps) { launch(it) }
        main.adapter = mainAdapter

        setupLibrary()
        setupExplorer()
        setupButtons()
        setupControl()
        applyTheme()
        stats()
        showCachedWeather()
    }

    override fun onResume() {
        super.onResume()
        clockHandler.removeCallbacks(clockRunnable)
        clockRunnable.run()
        refreshWeather(force = false)
    }

    override fun onPause() {
        clockHandler.removeCallbacks(clockRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        clockHandler.removeCallbacksAndMessages(null)
        weatherExecutor.shutdownNow()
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
        return map.values.sortedBy { it.label.lowercase(Locale.ROOT) }
    }

    private fun launch(app: AppInfo) {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(app.packageName)
            ?: packageManager.getLaunchIntentForPackage(app.packageName)
        if (intent != null) startActivity(intent) else toast("Не удалось открыть ${app.label}")
    }

    private fun setupLibrary() {
        val recycler = findViewById<RecyclerView>(R.id.rvAllAppsGrid)
        recycler.layoutManager = GridLayoutManager(this, 6)
        libAdapter = AppAdapter(apps) {
            library.visibility = View.GONE
            launch(it)
        }
        recycler.adapter = libAdapter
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

    private fun setupExplorer() {
        path = findViewById(R.id.tvFeCurrentPath)
        empty = findViewById(R.id.tvFeEmptyHint)
        storageInfo = findViewById(R.id.tvFeStorageInfo)
        grant = findViewById(R.id.btnFeGrantPerm)
        val recycler = findViewById<RecyclerView>(R.id.rvFileList)
        recycler.layoutManager = LinearLayoutManager(this)
        files = FileAdapter(
            emptyList(),
            { item -> if (item.isDirectory) browse(item.file) else openFile(item.file) },
            { item -> delete(item) }
        )
        recycler.adapter = files
        findViewById<View>(R.id.feNavInternal).setOnClickListener {
            browse(Environment.getExternalStorageDirectory())
        }
        findViewById<View>(R.id.feNavUsb).setOnClickListener { usb() }
        findViewById<View>(R.id.feNavDownloads).setOnClickListener {
            browse(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS))
        }
        findViewById<View>(R.id.feNavMovies).setOnClickListener {
            browse(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES))
        }
        findViewById<View>(R.id.btnFeUp).setOnClickListener {
            dir.parentFile?.let { browse(it) } ?: toast("Корневой каталог")
        }
        grant.setOnClickListener { permission() }
        findViewById<View>(R.id.btnCloseExplorer).setOnClickListener {
            explorer.visibility = View.GONE
        }
    }

    private fun openExplorer() {
        explorer.visibility = View.VISIBLE
        checkPermission()
        browse(dir)
        findViewById<View>(R.id.feNavInternal).requestFocus()
    }

    private fun checkPermission() {
        val allowed = if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this, Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
        grant.visibility = if (allowed) View.GONE else View.VISIBLE
    }

    private fun permission() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                ),
                101
            )
        }
    }

    private fun usb() {
        val devices = File("/storage").listFiles()
            ?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" && it.canRead() }
            .orEmpty()
        files.updateFiles(devices.map { FileItem(it, "USB • ${it.name}", true, it.absolutePath) })
        path.text = "/storage"
        empty.visibility = if (devices.isEmpty()) View.VISIBLE else View.GONE
        if (devices.isEmpty()) toast("USB не обнаружен")
    }

    private fun browse(directory: File) {
        dir = directory
        path.text = directory.absolutePath
        val list = directory.listFiles()
            ?.filterNot { it.name.startsWith(".") }
            ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase(Locale.ROOT) })
            .orEmpty()
        val mapped = list.map { file ->
            FileItem(
                file,
                file.name,
                file.isDirectory,
                if (file.isDirectory) "Папка • ${file.listFiles()?.size ?: 0}"
                else "Файл • ${size(file.length())}"
            )
        }
        files.updateFiles(mapped)
        empty.visibility = if (mapped.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openFile(file: File) {
        try {
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "*/*"
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(Uri.fromFile(file), mime)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
                    "Открыть с помощью"
                )
            )
        } catch (_: Exception) {
            toast("Нет приложения для открытия файла")
        }
    }

    private fun delete(item: FileItem) {
        AlertDialog.Builder(this)
            .setTitle("Удалить объект?")
            .setMessage("Удалить «${item.displayName}»?")
            .setPositiveButton("Удалить") { _, _ ->
                val deleted = if (item.isDirectory) item.file.deleteRecursively() else item.file.delete()
                if (deleted) browse(dir) else toast("Не удалось удалить")
            }
            .setNegativeButton("Отмена", null)
            .show()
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
        island.text = "Radik • ОЗУ: $free МБ"
        ram.text = "Свободно $free / $total МБ"
        try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            storage.text = "Свободно ${size(stat.availableBytes)} из ${size(stat.totalBytes)}"
            storageInfo.text = storage.text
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
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
        findViewById<View>(R.id.ccBtnAccent).setOnClickListener { chooseAccent() }
        findViewById<View>(R.id.ccBtnWallpaper).setOnClickListener { chooseWallpaper() }
        findViewById<View>(R.id.ccBtnWeatherLocation).setOnClickListener { editWeatherLocation() }
        findViewById<View>(R.id.ccBtnClose).setOnClickListener {
            control.visibility = View.GONE
            findViewById<View>(R.id.btnControlCenter).requestFocus()
        }
    }

    private fun setupButtons() {
        findViewById<View>(R.id.btnRemotePill).setOnClickListener {
            startActivity(Intent(this, RadikControlPairingActivity::class.java))
        }
        val openLibrary = {
            library.visibility = View.VISIBLE
            findViewById<View>(R.id.btnCloseLibrary).requestFocus()
        }
        findViewById<View>(R.id.btnFilesPill).setOnClickListener { openExplorer() }
        findViewById<View>(R.id.widgetFilesCard).setOnClickListener { openExplorer() }
        findViewById<View>(R.id.btnSearchPill).setOnClickListener { openLibrary() }
        findViewById<View>(R.id.btnControlCenter).setOnClickListener {
            control.visibility = View.VISIBLE
            findViewById<View>(R.id.ccBtnWifi).requestFocus()
        }
        findViewById<View>(R.id.widgetBoostCard).setOnClickListener {
            stats()
            toast("Память обновлена")
        }
        listOf(
            R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill,
            R.id.btnControlCenter, R.id.widgetFilesCard, R.id.widgetBoostCard
        ).forEach { id ->
            val view = findViewById<View>(id)
            view.setOnFocusChangeListener { focused, hasFocus ->
                focused.foreground = if (hasFocus) RadikMetroTheme.focusOutline(this) else null
            }
        }
    }

    private fun applyTheme() {
        homeRoot.background = RadikMetroTheme.wallpaper(this)
        val accent = RadikMetroTheme.accent(this)
        listOf(
            R.id.tvIslandStatus, R.id.tvWeatherIcon, R.id.tvWeatherStatus,
            R.id.tvWeatherLocation
        ).forEach { id -> findViewById<TextView>(id).setTextColor(accent) }
        findViewById<View>(R.id.weatherInfoCard).background =
            RadikMetroTheme.glassCard(this, accent)
    }

    private fun chooseAccent() {
        val labels = arrayOf(
            "Синий", "Голубой", "Фиолетовый", "Зелёный", "Оранжевый", "Розовый", "Свой HEX…"
        )
        val colors = intArrayOf(
            Color.rgb(10, 132, 255), Color.rgb(90, 200, 250),
            Color.rgb(191, 90, 242), Color.rgb(48, 209, 88),
            Color.rgb(255, 159, 10), Color.rgb(255, 55, 95)
        )
        AlertDialog.Builder(this)
            .setTitle("Акцентный цвет")
            .setItems(labels) { _, which ->
                if (which == labels.lastIndex) {
                    val input = EditText(this).apply {
                        hint = "#0A84FF"
                        setSingleLine(true)
                        inputType = InputType.TYPE_CLASS_TEXT
                        setText(String.format("#%06X", 0xFFFFFF and RadikMetroTheme.accent(this@MainActivity)))
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Свой цвет HEX")
                        .setView(input)
                        .setPositiveButton("Применить") { _, _ ->
                            try {
                                val parsed = Color.parseColor(input.text.toString().trim())
                                prefs.edit().putInt(KEY_ACCENT, parsed).apply()
                                applyTheme()
                            } catch (_: IllegalArgumentException) {
                                toast("Неверный HEX. Пример: #0A84FF")
                            }
                        }
                        .setNegativeButton("Отмена", null)
                        .show()
                } else {
                    prefs.edit().putInt(KEY_ACCENT, colors[which]).apply()
                    applyTheme()
                }
            }
            .show()
    }

    private fun chooseWallpaper() {
        val labels = arrayOf("Глубокий синий", "Фиолетовый космос", "Изумрудный", "Графитовый")
        AlertDialog.Builder(this)
            .setTitle("Обои главного экрана")
            .setItems(labels) { _, which ->
                prefs.edit().putInt(KEY_WALLPAPER, which).apply()
                applyTheme()
            }
            .show()
    }

    private fun editWeatherLocation() {
        val name = EditText(this).apply {
            hint = "Город / название"
            setSingleLine(true)
            setText(prefs.getString(KEY_CITY, DEFAULT_CITY))
        }
        val latitude = EditText(this).apply {
            hint = "Широта (например, 45.0355)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            setText(prefs.getString(KEY_LAT, DEFAULT_LAT))
        }
        val longitude = EditText(this).apply {
            hint = "Долгота (например, 38.9753)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setSingleLine(true)
            setText(prefs.getString(KEY_LON, DEFAULT_LON))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(name)
            addView(latitude)
            addView(longitude)
        }
        AlertDialog.Builder(this)
            .setTitle("Город и координаты погоды")
            .setView(panel)
            .setPositiveButton("Сохранить") { _, _ ->
                val lat = latitude.text.toString().trim().replace(',', '.').toDoubleOrNull()
                val lon = longitude.text.toString().trim().replace(',', '.').toDoubleOrNull()
                if (name.text.isNullOrBlank() || lat == null || lon == null ||
                    lat !in -90.0..90.0 || lon !in -180.0..180.0
                ) {
                    toast("Проверь город и координаты")
                } else {
                    prefs.edit()
                        .putString(KEY_CITY, name.text.toString().trim())
                        .putString(KEY_LAT, lat.toString())
                        .putString(KEY_LON, lon.toString())
                        .putLong(KEY_WEATHER_TIME, 0L)
                        .apply()
                    showCachedWeather()
                    refreshWeather(force = true)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showCachedWeather() {
        val temp = prefs.getString(KEY_WEATHER_TEMP, null)
        val code = prefs.getInt(KEY_WEATHER_CODE, -1)
        val city = prefs.getString(KEY_CITY, DEFAULT_CITY) ?: DEFAULT_CITY
        weatherLocation.text = city
        if (temp != null && code >= 0) {
            weatherTemp.text = "${temp.toDoubleOrNull()?.let { String.format(Locale.getDefault(), "%.0f°", it) } ?: "--°"}"
            weatherIcon.text = weatherEmoji(code)
            weatherStatus.text = weatherDescription(code)
        } else {
            weatherTemp.text = "--°"
            weatherIcon.text = "☁"
            weatherStatus.text = "Нет данных • нажмите «Настройки»"
        }
    }

    private fun refreshWeather(force: Boolean) {
        val cachedAt = prefs.getLong(KEY_WEATHER_TIME, 0L)
        if (!force && System.currentTimeMillis() - cachedAt < WEATHER_CACHE_MS) return
        val lat = prefs.getString(KEY_LAT, DEFAULT_LAT) ?: DEFAULT_LAT
        val lon = prefs.getString(KEY_LON, DEFAULT_LON) ?: DEFAULT_LON
        val city = prefs.getString(KEY_CITY, DEFAULT_CITY) ?: DEFAULT_CITY
        weatherExecutor.execute {
            try {
                val query = "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code,is_day&timezone=auto"
                val connection = URL(query).openConnection() as HttpURLConnection
                connection.connectTimeout = 7000
                connection.readTimeout = 7000
                connection.requestMethod = "GET"
                connection.setRequestProperty("Accept", "application/json")
                val payload = connection.inputStream.bufferedReader().use { it.readText() }
                connection.disconnect()
                val current = JSONObject(payload).getJSONObject("current")
                val temperature = current.getDouble("temperature_2m")
                val code = current.getInt("weather_code")
                prefs.edit()
                    .putString(KEY_WEATHER_TEMP, temperature.toString())
                    .putInt(KEY_WEATHER_CODE, code)
                    .putLong(KEY_WEATHER_TIME, System.currentTimeMillis())
                    .apply()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        weatherLocation.text = city
                        weatherTemp.text = String.format(Locale.getDefault(), "%.0f°", temperature)
                        weatherIcon.text = weatherEmoji(code)
                        weatherStatus.text = weatherDescription(code)
                    }
                }
            } catch (_: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        if (prefs.getString(KEY_WEATHER_TEMP, null) == null) {
                            weatherStatus.text = "Нет сети • показан резервный режим"
                        } else {
                            weatherStatus.text = "${weatherStatus.text} • кэш"
                        }
                    }
                }
            }
        }
    }

    private fun weatherEmoji(code: Int): String = when (code) {
        0 -> "☀"
        1, 2 -> "🌤"
        3 -> "☁"
        45, 48 -> "🌫"
        51, 53, 55, 56, 57 -> "🌦"
        61, 63, 65, 66, 67, 80, 81, 82 -> "🌧"
        71, 73, 75, 77, 85, 86 -> "❄"
        95, 96, 99 -> "⛈"
        else -> "☁"
    }

    private fun weatherDescription(code: Int): String = when (code) {
        0 -> "Ясно"
        1 -> "Преимущественно ясно"
        2 -> "Переменная облачность"
        3 -> "Пасмурно"
        45, 48 -> "Туман"
        51, 53, 55, 56, 57 -> "Морось"
        61, 63, 65, 66, 67 -> "Дождь"
        71, 73, 75, 77, 85, 86 -> "Снег"
        80, 81, 82 -> "Ливень"
        95, 96, 99 -> "Гроза"
        else -> "Погода"
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            explorer.visibility == View.VISIBLE -> {
                if (dir != Environment.getExternalStorageDirectory() && dir.parentFile != null) {
                    browse(dir.parentFile!!)
                } else explorer.visibility = View.GONE
            }
            library.visibility == View.VISIBLE -> library.visibility = View.GONE
            control.visibility == View.VISIBLE -> control.visibility = View.GONE
            else -> super.onBackPressed()
        }
    }

    companion object {
        private const val PREFS = "radik_home_preferences"
        private const val KEY_ACCENT = "accent_color"
        private const val KEY_WALLPAPER = "wallpaper_style"
        private const val KEY_CITY = "weather_city"
        private const val KEY_LAT = "weather_latitude"
        private const val KEY_LON = "weather_longitude"
        private const val KEY_WEATHER_TEMP = "weather_temperature"
        private const val KEY_WEATHER_CODE = "weather_code"
        private const val KEY_WEATHER_TIME = "weather_cached_at"
        private const val DEFAULT_CITY = "Краснодар"
        private const val DEFAULT_LAT = "45.0355"
        private const val DEFAULT_LON = "38.9753"
        private const val WEATHER_CACHE_MS = 3 * 60 * 60 * 1000L
    }
}
