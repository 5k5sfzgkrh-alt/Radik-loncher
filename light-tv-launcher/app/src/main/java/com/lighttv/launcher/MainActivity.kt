package com.lighttv.launcher

import android.Manifest
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.io.File
import java.util.Locale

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
    private lateinit var weatherSummary: TextView
    private lateinit var weatherController: RadikTimeWeatherAccentController

    private var dir = Environment.getExternalStorageDirectory()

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

        setupLibrary()
        setupExplorer()
        setupButtons()
        setupControl()
        stats()
    }

    override fun onStart() {
        super.onStart()
        weatherController.onStart()
    }

    override fun onStop() {
        weatherController.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        weatherController.onDestroy()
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
        libAdapter = AppAdapter(apps, {
            library.visibility = View.GONE
            launch(it)
        }) { weatherController.getAccentColor() }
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
        findViewById<View>(R.id.btnTerminalPill).setOnClickListener {
            startActivity(Intent(this, TerminalActivity::class.java))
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
            R.id.btnSearchPill, R.id.btnFilesPill, R.id.btnRemotePill, R.id.btnTerminalPill,
            R.id.btnControlCenter, R.id.widgetFilesCard, R.id.widgetBoostCard
        ).forEach { id ->
            val view = findViewById<View>(id)
            view.setOnFocusChangeListener { focused, hasFocus ->
                focused.foreground = if (hasFocus) RadikMetroTheme.focusOutline(this, weatherController.getAccentColor()) else null
            }
        }
    }

    private fun applyTheme(accentColor: Int, wallpaper: RadikWallpaperPreset) {
        homeRoot.background = wallpaper.toGradientDrawable()
        findViewById<View>(R.id.weatherInfoCard).background = RadikMetroTheme.glassCard(this, accentColor)
        island.setTextColor(accentColor)
        weatherSummary.setTextColor(accentColor)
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

}
