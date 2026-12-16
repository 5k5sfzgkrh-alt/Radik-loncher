package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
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
import java.util.Locale

/** Native Android View file browser. The Safari portal remains a separate web surface. */
class RadikTvFilesActivity : Activity() {
    private val repository = RadikNativeFileRepository()
    private val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var adapter: RadikNativeFilesAdapter
    private lateinit var directoryTitle: TextView
    private lateinit var pathLabel: TextView
    private lateinit var status: TextView
    private lateinit var search: EditText
    private lateinit var hiddenSwitch: android.widget.Switch
    private var currentPath = RadikNativeFileRepository.ROOT
    private var allItems: List<RadikNativeFileItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(242, 242, 247)
        window.navigationBarColor = Color.rgb(242, 242, 247)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or
            View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(R.layout.activity_radik_native_files)

        directoryTitle = findViewById(R.id.filesTitle)
        pathLabel = findViewById(R.id.filesPath)
        status = findViewById(R.id.filesStatus)
        search = findViewById(R.id.filesSearch)
        hiddenSwitch = findViewById(R.id.filesShowHidden)
        val list = findViewById<RecyclerView>(R.id.filesRecycler)
        adapter = RadikNativeFilesAdapter(::onItemClick, ::showItemActions)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        list.setHasFixedSize(true)
        list.itemAnimator = null

        findViewById<View>(R.id.filesBack).setOnClickListener { navigateUp() }
        findViewById<View>(R.id.filesRefresh).setOnClickListener { refresh() }
        findViewById<View>(R.id.filesShortcutInternal).setOnClickListener { navigate(RadikNativeFileRepository.ROOT) }
        findViewById<View>(R.id.filesShortcutDownload).setOnClickListener { navigate(RadikNativeFileRepository.ROOT + "/Download") }
        findViewById<View>(R.id.filesShortcutDocuments).setOnClickListener { navigate(RadikNativeFileRepository.ROOT + "/Documents") }
        hiddenSwitch.setOnCheckedChangeListener { _, _ -> applyFilter() }
        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = applyFilter()
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
        refresh()
    }

    private fun navigate(path: String) {
        val root = File(RadikNativeFileRepository.ROOT).canonicalPath
        val candidate = try { File(path).canonicalPath } catch (_: Exception) { return }
        if (candidate != root && !candidate.startsWith(root + File.separator)) {
            toast("Путь вне внутреннего хранилища недоступен")
            return
        }
        currentPath = candidate
        search.setText("")
        refresh()
    }

    private fun navigateUp() {
        if (currentPath == RadikNativeFileRepository.ROOT) return
        val parent = File(currentPath).parentFile?.canonicalPath ?: RadikNativeFileRepository.ROOT
        navigate(parent)
    }

    private fun refresh() {
        directoryTitle.text = File(currentPath).name.ifEmpty { "Внутренняя память" }
        pathLabel.text = currentPath
        findViewById<View>(R.id.filesBack).isEnabled = currentPath != RadikNativeFileRepository.ROOT
        status.text = "Читаю каталог…"
        screenScope.launch {
            try {
                val items = withContext(Dispatchers.IO) { repository.list(currentPath) }
                allItems = items
                applyFilter()
                val visibleCount = items.count { hiddenSwitch.isChecked || !it.isHidden }
                status.text = if (visibleCount == 0) "Папка пуста" else "$visibleCount элементов"
                if (adapter.itemCount > 0) {
                    findViewById<RecyclerView>(R.id.filesRecycler).post {
                        if (findViewById<RecyclerView>(R.id.filesRecycler).findFocus() == null) {
                            findViewById<RecyclerView>(R.id.filesRecycler).getChildAt(0)?.requestFocus()
                        }
                    }
                }
            } catch (error: Exception) {
                allItems = emptyList()
                adapter.submitList(emptyList())
                status.text = error.message ?: "Не удалось прочитать папку"
            }
        }
    }

    private fun applyFilter() {
        if (!::adapter.isInitialized) return
        val query = search.text?.toString()?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val filtered = allItems.filter { item ->
            (hiddenSwitch.isChecked || !item.isHidden) &&
                (query.isEmpty() || item.name.lowercase(Locale.ROOT).contains(query))
        }
        adapter.submitList(filtered)
        if (filtered.isEmpty() && allItems.isNotEmpty()) status.text = "Ничего не найдено"
        else if (allItems.isEmpty()) status.text = "Папка пуста или нет доступа"
        else status.text = "${filtered.size} элементов"
    }

    private fun onItemClick(item: RadikNativeFileItem) {
        if (item.isDirectory) navigate(item.path) else openFile(item)
    }

    private fun showItemActions(item: RadikNativeFileItem) {
        val actions = arrayOf("Открыть", "Копировать путь", "Переименовать", "Удалить")
        AlertDialog.Builder(this)
            .setTitle(item.name)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> onItemClick(item)
                    1 -> copyPath(item.path)
                    2 -> renameItem(item)
                    3 -> confirmDelete(item)
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun copyPath(path: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Путь к файлу", path))
        toast("Путь скопирован")
    }

    private fun renameItem(item: RadikNativeFileItem) {
        val input = EditText(this).apply {
            setSingleLine(true)
            setText(item.name)
            setSelection(text.length)
            hint = "Новое имя"
        }
        AlertDialog.Builder(this).setTitle("Переименовать")
            .setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isBlank() || newName == "." || newName == ".." ||
                    newName.contains('/') || newName.contains('\\')) {
                    toast("Недопустимое имя")
                } else runFileAction { repository.rename(item.path, newName) }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun confirmDelete(item: RadikNativeFileItem) {
        AlertDialog.Builder(this).setTitle("Удалить?")
            .setMessage("«${item.name}» будет удалён без корзины.")
            .setPositiveButton("Удалить") { _, _ -> runFileAction { repository.delete(item.path) } }
            .setNegativeButton("Отмена", null)
            .show()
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
        if (extension in setOf("txt", "json", "xml", "log", "md", "ini", "cfg", "prop", "conf")) {
            screenScope.launch {
                try {
                    val text = withContext(Dispatchers.IO) { repository.readText(item.path) }
                    val body = TextView(this@RadikTvFilesActivity).apply {
                        setTextColor(Color.rgb(28, 28, 30))
                        textSize = 14f
                        setTextIsSelectable(true)
                        setPadding(20, 16, 20, 16)
                        this.text = text
                    }
                    val scroll = android.widget.ScrollView(this@RadikTvFilesActivity).apply { addView(body) }
                    AlertDialog.Builder(this@RadikTvFilesActivity).setTitle(item.name)
                        .setView(scroll).setPositiveButton("Закрыть", null).show()
                } catch (error: Exception) { toast(error.message ?: "Не удалось открыть текст") }
            }
            return
        }
        try {
            val file = File(item.path)
            val uri: Uri = RootFileProvider.createUri(this, file)
            val mime = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(extension) ?: if (extension == "apk") {
                    "application/vnd.android.package-archive"
                } else "application/octet-stream"
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Открыть файл"))
        } catch (_: Exception) {
            toast("Нет приложения для открытия этого файла")
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (currentPath != RadikNativeFileRepository.ROOT) {
                navigateUp()
                return true
            }
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        screenScope.cancel()
        super.onDestroy()
    }
}
