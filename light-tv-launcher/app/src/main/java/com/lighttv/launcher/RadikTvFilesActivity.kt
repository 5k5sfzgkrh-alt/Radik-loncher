package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Dark landscape file manager designed for Android TV remotes. */
class RadikTvFilesActivity : Activity() {
    private val repository = RadikNativeFileRepository()
    private val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val clockHandler = Handler(Looper.getMainLooper())
    private lateinit var adapter: RadikNativeFilesAdapter
    private lateinit var directoryTitle: TextView
    private lateinit var pathLabel: TextView
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var hiddenSwitch: android.widget.Switch
    private lateinit var panelTitle: TextView
    private lateinit var panelMeta: TextView
    private lateinit var recycler: RecyclerView
    private var currentPath = RadikNativeFileRepository.ROOT
    private var allItems: List<RadikNativeFileItem> = emptyList()
    private var selectedItem: RadikNativeFileItem? = null
    private var selectionMode = false
    private val selectedPaths = linkedSetOf<String>()
    private var sortMode = 0
    private val clockTick = object : Runnable {
        override fun run() {
            findViewById<TextView>(R.id.filesClock).text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
            clockHandler.postDelayed(this, 30_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(14,16,21)
        window.navigationBarColor = Color.rgb(14,16,21)
        window.decorView.systemUiVisibility = 0
        setContentView(R.layout.activity_radik_native_files)
        directoryTitle = findViewById(R.id.filesTitle)
        pathLabel = findViewById(R.id.filesPath)
        status = findViewById(R.id.filesStatus)
        search = findViewById(R.id.filesSearch)
        hiddenSwitch = findViewById(R.id.filesShowHidden)
        panelTitle = findViewById(R.id.filesPanelTitle)
        panelMeta = findViewById(R.id.filesPanelMeta)
        recycler = findViewById(R.id.filesRecycler)
        adapter = RadikNativeFilesAdapter(::onItemClick, ::showItemActions, ::showSelectedItem)
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter
        recycler.setHasFixedSize(true)
        recycler.itemAnimator = null

        bindClick(R.id.filesBack) { navigateUp() }
        bindClick(R.id.filesRefresh) { refresh() }
        bindClick(R.id.filesShortcutInternal) { navigate(RadikNativeFileRepository.ROOT) }
        bindClick(R.id.filesShortcutDownload) { navigate(RadikNativeFileRepository.ROOT + "/Download") }
        bindClick(R.id.filesShortcutDocuments) { navigate(RadikNativeFileRepository.ROOT + "/Documents") }
        bindClick(R.id.filesShortcutVideos) { navigate(RadikNativeFileRepository.ROOT + "/Movies") }
        bindClick(R.id.filesShortcutMusic) { navigate(RadikNativeFileRepository.ROOT + "/Music") }
        bindClick(R.id.filesCreateFolder) { createFolder() }
        bindClick(R.id.filesSelect) { toggleSelectionMode() }
        bindClick(R.id.filesSort) { chooseSort() }
        bindClick(R.id.filesActionOpen) { selectedItem?.let(::onItemClick) }
        bindClick(R.id.filesActionCopy) { selectedItem?.let { copyPath(it.path) } }
        bindClick(R.id.filesActionRename) { selectedItem?.let(::renameItem) }
        bindClick(R.id.filesActionDelete) { selectedItem?.let(::confirmDelete) }
        bindClick(R.id.filesActionInfo) { selectedItem?.let(::showProperties) }
        hiddenSwitch.setOnCheckedChangeListener { _, _ -> applyFilter() }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        clockHandler.post(clockTick)
        updateStorage()
        refresh()
        findViewById<View>(R.id.filesShortcutInternal).requestFocus()
    }

    private fun bindClick(id: Int, action: () -> Unit) {
        findViewById<View>(id).setOnClickListener { action() }
    }

    private fun navigate(path: String) {
        val root = File(RadikNativeFileRepository.ROOT).canonicalPath
        val candidate = try { File(path).canonicalPath } catch (_: Exception) { return }
        if (candidate != root && !candidate.startsWith(root + File.separator)) {
            toast("Путь вне внутреннего хранилища недоступен"); return
        }
        currentPath = candidate
        selectedItem = null
        selectedPaths.clear()
        search.setText("")
        refresh()
    }

    private fun navigateUp() {
        if (currentPath == RadikNativeFileRepository.ROOT) { finish(); return }
        navigate(File(currentPath).parentFile?.canonicalPath ?: RadikNativeFileRepository.ROOT)
    }

    private fun refresh() {
        directoryTitle.text = File(currentPath).name.ifEmpty { "Внутренняя память" }
        pathLabel.text = currentPath
        findViewById<View>(R.id.filesBack).isEnabled = true
        status.text = "Читаю каталог…"
        updateStorage()
        screenScope.launch {
            try {
                allItems = withContext(Dispatchers.IO) { repository.list(currentPath) }
                applyFilter()
                if (adapter.itemCount > 0) recycler.post { if (recycler.findFocus() == null) recycler.getChildAt(0)?.requestFocus() }
            } catch (error: Exception) {
                allItems = emptyList(); adapter.submitList(emptyList())
                status.text = error.message ?: "Не удалось прочитать папку"
            }
        }
    }

    private fun applyFilter() {
        if (!::adapter.isInitialized) return
        val query = search.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val filtered = allItems.filter { (hiddenSwitch.isChecked || !it.isHidden) && (query.isEmpty() || it.name.lowercase(Locale.ROOT).contains(query)) }
        val sorted = when (sortMode) {
            1 -> filtered.sortedWith(compareBy<RadikNativeFileItem> { !it.isDirectory }.thenBy { it.name.lowercase() })
            2 -> filtered.sortedByDescending { it.modifiedAtSeconds }
            else -> filtered.sortedWith(compareBy<RadikNativeFileItem> { !it.isDirectory }.thenBy { it.name.lowercase() })
        }
        adapter.submitList(sorted)
        status.text = when {
            sorted.isEmpty() && query.isNotEmpty() -> "Ничего не найдено"
            sorted.isEmpty() -> "Папка пуста или нет доступа"
            else -> "${sorted.size} элементов" + if (selectionMode) " · выбрано: ${selectedPaths.size}" else ""
        }
    }

    private fun showSelectedItem(item: RadikNativeFileItem) {
        selectedItem = item
        panelTitle.text = item.name
        panelMeta.text = if (item.isDirectory) "Папка · ${item.sizeOrCount} элементов" else formatSize(item.sizeOrCount)
        findViewById<View>(R.id.filesActionOpen).isEnabled = true
        findViewById<View>(R.id.filesActionCopy).isEnabled = true
        findViewById<View>(R.id.filesActionRename).isEnabled = true
        findViewById<View>(R.id.filesActionDelete).isEnabled = true
        findViewById<View>(R.id.filesActionInfo).isEnabled = true
        if (selectionMode && selectedPaths.contains(item.path)) status.text = "Выбрано: ${selectedPaths.size}"
    }

    private fun onItemClick(item: RadikNativeFileItem) {
        if (selectionMode) {
            if (!selectedPaths.add(item.path)) selectedPaths.remove(item.path)
            status.text = "Выбрано: ${selectedPaths.size}"
            showSelectedItem(item)
            return
        }
        if (item.isDirectory) navigate(item.path) else openFile(item)
    }

    private fun toggleSelectionMode() {
        selectionMode = !selectionMode
        selectedPaths.clear()
        (findViewById<TextView>(R.id.filesSelect)).text = if (selectionMode) "Готово" else "✓  Выбрать"
        status.text = if (selectionMode) "Режим выбора: OK отмечает элементы" else "Выбор завершён"
        applyFilter()
    }

    private fun chooseSort() {
        val options = arrayOf("По имени (А–Я)", "Папки сверху", "Сначала новые")
        AlertDialog.Builder(this).setTitle("Сортировка").setSingleChoiceItems(options, sortMode) { dialog, which ->
            sortMode = which; dialog.dismiss(); applyFilter()
        }.setNegativeButton("Отмена", null).show()
    }

    private fun createFolder() {
        val input = EditText(this).apply { hint = "Название папки"; setSingleLine(true) }
        AlertDialog.Builder(this).setTitle("Новая папка").setView(input)
            .setPositiveButton("Создать") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank() || name.contains("/") || name.contains("\\") || name == "." || name == "..") toast("Недопустимое имя")
                else runFileAction { RadikWebFileManager.createFolder(currentPath, name) }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun showItemActions(item: RadikNativeFileItem) {
        showSelectedItem(item)
        AlertDialog.Builder(this).setTitle(item.name)
            .setItems(arrayOf("Открыть", "Копировать путь", "Переименовать", "Удалить", "Свойства")) { _, which ->
                when (which) {
                    0 -> onItemClick(item); 1 -> copyPath(item.path); 2 -> renameItem(item)
                    3 -> confirmDelete(item); 4 -> showProperties(item)
                }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun copyPath(path: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Путь к файлу", path)); toast("Путь скопирован")
    }

    private fun renameItem(item: RadikNativeFileItem) {
        val input = EditText(this).apply { setSingleLine(true); setText(item.name); setSelection(text.length) }
        AlertDialog.Builder(this).setTitle("Переименовать").setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isBlank() || name == "." || name == ".." || name.contains("/") || name.contains("\\")) toast("Недопустимое имя")
                else runFileAction { repository.rename(item.path, name) }
            }.setNegativeButton("Отмена", null).show()
    }

    private fun confirmDelete(item: RadikNativeFileItem) {
        AlertDialog.Builder(this).setTitle("Удалить?")
            .setMessage("«${item.name}» будет удалён без корзины.")
            .setPositiveButton("Удалить") { _, _ -> runFileAction { repository.delete(item.path) } }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showProperties(item: RadikNativeFileItem) {
        val modified = if (item.modifiedAtSeconds > 0) SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(item.modifiedAtSeconds * 1000)) else "Неизвестно"
        val kind = if (item.isDirectory) "Папка · ${item.sizeOrCount} элементов" else "Файл · ${formatSize(item.sizeOrCount)}"
        AlertDialog.Builder(this).setTitle("Свойства: ${item.name}")
            .setMessage("$kind\nИзменён: $modified\nПуть: ${item.path}")
            .setPositiveButton("Закрыть", null).show()
    }

    private fun runFileAction(action: () -> org.json.JSONObject) {
        status.text = "Выполняю…"
        screenScope.launch {
            val result = withContext(Dispatchers.IO) { action() }
            val message = result.optString("message", "Готово")
            toast(message)
            if (result.optBoolean("ok")) refresh() else status.text = message
        }
    }

    private fun openFile(item: RadikNativeFileItem) {
        val extension = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (extension in setOf("txt","json","xml","log","md","ini","cfg","prop","conf")) {
            screenScope.launch {
                try {
                    val text = withContext(Dispatchers.IO) { repository.readText(item.path) }
                    val body = TextView(this@RadikTvFilesActivity).apply { setTextColor(Color.WHITE); textSize = 15f; setTextIsSelectable(true); setPadding(22,18,22,18); this.text = text }
                    val scroll = android.widget.ScrollView(this@RadikTvFilesActivity).apply { addView(body) }
                    AlertDialog.Builder(this@RadikTvFilesActivity).setTitle(item.name).setView(scroll).setPositiveButton("Закрыть", null).show()
                } catch (error: Exception) { toast(error.message ?: "Не удалось открыть текст") }
            }; return
        }
        try {
            val uri: Uri = RootFileProvider.createUri(this, File(item.path))
            val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: if (extension == "apk") "application/vnd.android.package-archive" else "application/octet-stream"
            val intent = Intent(Intent.ACTION_VIEW).apply { setDataAndType(uri, mime); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            startActivity(Intent.createChooser(intent, "Открыть файл"))
        } catch (_: Exception) { toast("Нет приложения для открытия этого файла") }
    }

    private fun updateStorage() {
        try {
            val stat = StatFs(RadikNativeFileRepository.ROOT)
            val free = stat.availableBytes / (1024.0 * 1024 * 1024)
            val total = stat.totalBytes / (1024.0 * 1024 * 1024)
            findViewById<TextView>(R.id.filesStorage).text = String.format(Locale.getDefault(), "Свободно: %.1f из %.1f ГБ", free, total)
        } catch (_: Exception) { findViewById<TextView>(R.id.filesStorage).text = "Память: —" }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes Б"
        bytes < 1024L*1024 -> String.format(Locale.getDefault(), "%.1f КБ", bytes/1024.0)
        bytes < 1024L*1024*1024 -> String.format(Locale.getDefault(), "%.1f МБ", bytes/(1024.0*1024))
        else -> String.format(Locale.getDefault(), "%.2f ГБ", bytes/(1024.0*1024*1024))
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) { navigateUp(); return true }
        if (keyCode == KeyEvent.KEYCODE_MENU && selectedItem != null) { showItemActions(selectedItem!!); return true }
        return super.onKeyDown(keyCode, event)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    override fun onDestroy() { clockHandler.removeCallbacks(clockTick); screenScope.cancel(); super.onDestroy() }
}