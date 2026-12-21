package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Dark Apple Files-inspired TV browser.
 * User-storage operations are delegated to RadikWebFileManager, which validates
 * every path and rejects destructive operations outside /storage/emulated/0.
 * System/vendor/partition browsing remains read-only.
 */
class FileManagerActivity : Activity() {
    private val bg = Color.rgb(0, 0, 0)
    private val surface = Color.rgb(28, 28, 30)
    private val surfaceAlt = Color.rgb(44, 44, 46)
    private val blue = Color.rgb(10, 132, 255)
    private val textColor = Color.rgb(245, 245, 247)
    private val secondary = Color.rgb(152, 152, 157)
    private val line = Color.rgb(56, 56, 58)
    private val selected = Color.rgb(20, 43, 69)
    private val storageRoot = "/storage/emulated/0"
    private val maxEntries = 350
    private var currentPath = storageRoot
    private var rootAvailable = false
    private var selectionMode = false
    private val selectedPaths = linkedSetOf<String>()
    private var currentEntries: List<Entry> = emptyList()
    private var focusedEntry: Entry? = null
    private lateinit var content: GridLayout
    private lateinit var detailsPanel: LinearLayout
    private lateinit var pathLabel: TextView
    private lateinit var rootLabel: TextView
    private lateinit var selectionLabel: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        renderShell()
        runCommand("id", useRoot = true) { code, output ->
            rootAvailable = code == 0 && output.contains("uid=0")
            rootLabel.text = if (rootAvailable) "ROOT доступен" else "Ограниченный доступ"
            loadDirectory()
        }
    }

    private fun renderShell() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(12))
            setBackgroundColor(bg)
        }
        root.addView(TextView(this).apply {
            text = "Файлы"
            textSize = 25f
            setTextColor(textColor)
            typeface = Typeface.DEFAULT_BOLD
        })
        rootLabel = TextView(this).apply {
            text = "Проверка доступа…"
            textSize = 12f
            setTextColor(secondary)
            setPadding(0, dp(3), 0, dp(8))
        }
        root.addView(rootLabel)
        pathLabel = TextView(this).apply {
            text = currentPath
            textSize = 13f
            setTextColor(textColor)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(surfaceAlt, line)
            maxLines = 2
        }
        root.addView(pathLabel)
        val firstActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addAction(firstActions, "↑ Вверх") { navigate(File(currentPath).parent ?: "/") }
        addAction(firstActions, "＋ Папка") { createFolder() }
        addAction(firstActions, "Выбор") {
            selectionMode = !selectionMode
            if (!selectionMode) selectedPaths.clear()
            updateSelectionLabel()
            loadDirectory()
        }
        addAction(firstActions, "Действия") { showBulkActions() }
        root.addView(firstActions)
        val secondActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addAction(secondActions, "Разделы") { showPartitions() }
        addAction(secondActions, "Обновить") { loadDirectory() }
        addAction(secondActions, "Закрыть") { finish() }
        root.addView(secondActions)
        val shortcuts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("/storage", "/system", "/vendor", "/data", "/product", "/odm").forEach { path ->
            addAction(shortcuts, path.removePrefix("/")) { navigate(path) }
        }
        root.addView(shortcuts)
        selectionLabel = TextView(this).apply {
            text = " "
            textSize = 12f
            setTextColor(blue)
            setPadding(dp(4), dp(5), dp(4), dp(5))
        }
        root.addView(selectionLabel)
        val workspace = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        content = GridLayout(this).apply {
            columnCount = 2
            useDefaultMargins = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        scroll.addView(content)
        workspace.addView(scroll, LinearLayout.LayoutParams(0, -1, 2.25f))
        detailsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = rounded(surface, line)
            addView(TextView(this@FileManagerActivity).apply {
                text = "СВЕДЕНИЯ"
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(blue)
            })
            addView(message("Выбери файл или папку. Здесь появятся сведения и действия."))
        }
        workspace.addView(detailsPanel, LinearLayout.LayoutParams(0, -1, 1f).apply {
            setMargins(dp(8), dp(4), 0, dp(4))
        })
        root.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
        root.post { applySystemMousePointer(root) }
    }


    private fun applySystemMousePointer(view: View) {
        val arrow = android.view.PointerIcon.getSystemIcon(this, android.view.PointerIcon.TYPE_ARROW)
        view.pointerIcon = arrow
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) applySystemMousePointer(view.getChildAt(index))
        }
    }

    private fun addAction(parent: LinearLayout, label: String, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(blue)
            background = rounded(surfaceAlt, line)
            setOnFocusChangeListener { view, focused ->
                view.background = rounded(if (focused) selected else surfaceAlt, if (focused) blue else line)
            }
            setOnClickListener { action() }
        }
        parent.addView(button, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
            setMargins(dp(3), dp(3), dp(3), dp(3))
        })
    }

    private fun rounded(color: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = dp(12).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun tileColor(entry: Entry): Int = when {
        entry.directory -> Color.rgb(0, 80, 239)
        entry.name.endsWith(".apk", true) -> Color.rgb(250, 104, 0)
        listOf(".mp4", ".mkv", ".avi", ".mov", ".webm").any { entry.name.endsWith(it, true) } -> Color.rgb(170, 0, 255)
        listOf(".jpg", ".jpeg", ".png", ".webp", ".gif").any { entry.name.endsWith(it, true) } -> Color.rgb(0, 171, 169)
        listOf(".mp3", ".m4a", ".flac", ".wav", ".ogg").any { entry.name.endsWith(it, true) } -> Color.rgb(96, 169, 23)
        listOf(".pdf", ".txt", ".doc", ".docx", ".xls", ".xlsx").any { entry.name.endsWith(it, true) } -> Color.rgb(27, 161, 226)
        else -> Color.rgb(64, 64, 68)
    }

    private fun tileBackground(entry: Entry, focused: Boolean, selectedState: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(if (selectedState) selected else tileColor(entry))
            cornerRadius = dp(14).toFloat()
            setStroke(dp(if (focused) 4 else if (selectedState) 2 else 1),
                if (focused) Color.WHITE else if (selectedState) blue else Color.rgb(92, 92, 96))
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun navigate(path: String) {
        currentPath = File(path).absoluteFile.toPath().normalize().toString()
        selectedPaths.clear()
        selectionMode = false
        pathLabel.text = currentPath
        updateSelectionLabel()
        loadDirectory()
    }

    private fun isUserStorage(path: String): Boolean {
        return try {
            val root = File(storageRoot).canonicalPath
            val candidate = File(path).canonicalPath
            candidate == root || candidate.startsWith(root + File.separator)
        } catch (_: Exception) { false }
    }

    private fun loadDirectory() {
        if (!::content.isInitialized) return
        pathLabel.text = currentPath
        content.removeAllViews()
        content.addView(message("Загрузка…"))
        val path = currentPath
        if (!rootAvailable) {
            val local = try { File(path).listFiles()?.take(maxEntries) } catch (_: Exception) { null }
            if (local != null) {
                showEntries(local.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                    .map { Entry(it.name, it.isDirectory, it.absolutePath, if (it.isDirectory) 0L else it.length()) })
            } else showError("Нет доступа к этому каталогу.")
            return
        }
        runCommand("ls -1Ap -- ${shellQuote(path)}", useRoot = true) { code, output ->
            if (path != currentPath) return@runCommand
            if (code != 0) {
                showError(output.ifBlank { "Каталог недоступен или не смонтирован." })
            } else {
                val entries = output.lineSequence()
                    .map { it.trimEnd() }
                    .filter { it.isNotBlank() && it != "./" && it != "../" }
                    .take(maxEntries)
                    .map { raw ->
                        val directory = raw.endsWith("/")
                        val name = raw.removeSuffix("/")
                        val entryPath = if (path == "/") "/$name" else "$path/$name"
                        val file = File(entryPath)
                        Entry(name, directory, entryPath, if (directory) 0L else file.length())
                    }
                    .sortedWith(compareBy<Entry> { !it.directory }.thenBy { it.name.lowercase() })
                    .toList()
                showEntries(entries)
            }
        }
    }

    private fun showEntries(entries: List<Entry>) {
        currentEntries = entries
        content.removeAllViews()
        updateSelectionLabel()
        if (entries.isEmpty()) {
            content.addView(message("Папка пуста."))
            detailsPanel.removeAllViews()
            detailsPanel.addView(message("В этой папке пока нет файлов и папок."))
            return
        }
        entries.forEach { entry ->
            val isSelected = selectedPaths.contains(entry.path)
            val tile = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = tileBackground(entry, false, isSelected)
                setOnFocusChangeListener { view, focused ->
                    if (focused) showDetails(entry)
                    view.background = tileBackground(entry, focused, selectedPaths.contains(entry.path))
                }
                setOnClickListener {
                    if (selectionMode) toggleSelection(entry)
                    else openEntry(entry)
                }
                setOnLongClickListener {
                    if (isUserStorage(entry.path)) showEntryActions(entry) else showInfo(entry)
                    true
                }
            }
            val icon = TextView(this).apply {
                text = when {
                    selectionMode && isSelected -> "✓"
                    selectionMode -> if (entry.directory) "📁" else "📄"
                    entry.directory -> "📁"
                    entry.name.endsWith(".apk", true) -> "📦"
                    else -> "📄"
                }
                textSize = 34f
                gravity = Gravity.CENTER
                setTextColor(if (isSelected) blue else textColor)
            }
            tile.addView(icon, LinearLayout.LayoutParams(-1, dp(58)))
            tile.addView(TextView(this).apply {
                text = entry.name
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                includeFontPadding = true
                minHeight = dp(38)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = View.VISIBLE
            }, LinearLayout.LayoutParams(-1, dp(42)))
            tile.addView(TextView(this).apply {
                text = if (entry.directory) "ПАПКА" else formatSize(entry.size)
                textSize = 11f
                setTextColor(if (isSelected) blue else secondary)
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, dp(22)))
            val params = GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED),
                GridLayout.spec(GridLayout.UNDEFINED, 1f)
            ).apply {
                width = 0
                height = dp(148)
                setMargins(dp(6), dp(6), dp(6), dp(6))
            }
            content.addView(tile, params)
        }
        if (entries.size >= maxEntries) content.addView(message("Показаны первые $maxEntries записей."))
        content.post { applySystemMousePointer(window.decorView) }
        val stillPresent = focusedEntry?.let { focused -> entries.any { it.path == focused.path } } == true
        if (!stillPresent) {
            focusedEntry = entries.first()
            content.getChildAt(0)?.requestFocus()
            showDetails(entries.first())
        } else {
            focusedEntry?.let { showDetails(it) }
        }
    }

    private fun showDetails(entry: Entry) {
        focusedEntry = entry
        detailsPanel.removeAllViews()
        detailsPanel.addView(TextView(this).apply {
            text = "СВЕДЕНИЯ"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(blue)
        })
        detailsPanel.addView(TextView(this).apply {
            text = if (entry.directory) "📁" else if (entry.name.endsWith(".apk", true)) "📦" else "📄"
            textSize = 42f
            setPadding(0, dp(12), 0, dp(8))
        })
        detailsPanel.addView(TextView(this).apply {
            text = entry.name
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(textColor)
            maxLines = 3
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        detailsPanel.addView(TextView(this).apply {
            text = (if (entry.directory) "Папка" else "Файл") +
                "\nРазмер: " + (if (entry.directory) "—" else formatSize(entry.size)) +
                "\n\nПуть:\n" + entry.path
            textSize = 12f
            setTextColor(secondary)
            setPadding(0, dp(10), 0, dp(14))
        })
        addDetailsAction("Открыть") { openEntry(entry) }
        if (isUserStorage(entry.path) && entry.path != storageRoot) {
            addDetailsAction("Действия") { showEntryActions(entry) }
        }
        addDetailsAction(if (selectedPaths.contains(entry.path)) "Снять выделение" else "Выбрать") {
            toggleSelection(entry)
        }
    }

    private fun addDetailsAction(label: String, action: () -> Unit) {
        val button = Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(blue)
            background = rounded(surfaceAlt, line)
            setOnFocusChangeListener { view, focused ->
                view.background = rounded(if (focused) selected else surfaceAlt, if (focused) blue else line)
            }
            setOnClickListener { action() }
        }
        detailsPanel.addView(button, LinearLayout.LayoutParams(-1, dp(44)).apply {
            setMargins(0, dp(4), 0, dp(4))
        })
    }

    private fun toggleSelection(entry: Entry) {
        if (!selectionMode) selectionMode = true
        if (!selectedPaths.add(entry.path)) selectedPaths.remove(entry.path)
        showEntries(currentEntries)
    }

    private fun updateSelectionLabel() {
        if (!::selectionLabel.isInitialized) return
        selectionLabel.text = when {
            selectedPaths.isEmpty() -> if (selectionMode) "Режим выбора" else " "
            else -> "Выбрано: ${selectedPaths.size}"
        }
    }

    private fun openEntry(entry: Entry) {
        if (entry.directory) navigate(entry.path)
        else if (entry.name.endsWith(".apk", true)) {
            Toast.makeText(this, "Подготовка APK…", Toast.LENGTH_SHORT).show()
            ApkTransferManager.requestInstallFile(this, File(entry.path)) { result ->
                if (!isFinishing) Toast.makeText(this, result, Toast.LENGTH_LONG).show()
            }
        } else preview(entry)
    }

    private fun showEntryActions(entry: Entry) {
        val options = mutableListOf("Открыть", "Сведения")
        val writable = isUserStorage(entry.path)
        if (writable && entry.path != storageRoot) {
            options.addAll(listOf("Переименовать", "Копировать", "Переместить", "Удалить"))
        }
        AlertDialog.Builder(this)
            .setTitle(entry.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Открыть" -> openEntry(entry)
                    "Сведения" -> showInfo(entry)
                    "Переименовать" -> renameEntry(entry)
                    "Копировать" -> askDestination("Копировать в папку") { destination ->
                        runFileOperation { RadikWebFileManager.copy(entry.path, destination) }
                    }
                    "Переместить" -> showFolderPicker("Переместить сюда") { destination ->
                        runFileOperation { RadikWebFileManager.move(entry.path, destination) }
                    }
                    "Удалить" -> confirmDelete(listOf(entry.path))
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun showInfo(entry: Entry) {
        val body = buildString {
            append(if (entry.directory) "Папка" else "Файл")
            append("\nРазмер: ").append(if (entry.directory) "—" else formatSize(entry.size))
            append("\nПуть: ").append(entry.path)
        }
        AlertDialog.Builder(this).setTitle(entry.name).setMessage(body)
            .setPositiveButton("Открыть") { _, _ -> openEntry(entry) }
            .setNegativeButton("Закрыть", null).show()
    }

    private fun createFolder() {
        if (!isUserStorage(currentPath)) {
            Toast.makeText(this, "Создание разрешено только во внутренней памяти.", Toast.LENGTH_SHORT).show()
            return
        }
        val input = EditText(this).apply {
            hint = "Имя папки"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this).setTitle("Новая папка").setView(input)
            .setPositiveButton("Создать") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) runFileOperation { RadikWebFileManager.createFolder(currentPath, name) }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun renameEntry(entry: Entry) {
        val input = EditText(this).apply {
            setText(entry.name)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this).setTitle("Переименовать").setView(input)
            .setPositiveButton("Сохранить") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty() && name != entry.name) {
                    runFileOperation { RadikWebFileManager.rename(entry.path, name) }
                }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showFolderPicker(title: String, callback: (String) -> Unit) {
        var pickerPath = currentPath.takeIf { isUserStorage(it) } ?: storageRoot
        lateinit var show: (String) -> Unit
        show = { requestedPath ->
            val safePath = try { File(requestedPath).canonicalPath } catch (_: Exception) { storageRoot }
            if (!isUserStorage(safePath)) {
                Toast.makeText(this, "Можно выбрать только папку во внутренней памяти.", Toast.LENGTH_SHORT).show()
            } else {
                pickerPath = safePath
                runCommand("ls -1Ap -- ${shellQuote(pickerPath)}", useRoot = rootAvailable) { code, output ->
                    if (code != 0) {
                        Toast.makeText(this, "Не удалось прочитать папку назначения.", Toast.LENGTH_LONG).show()
                        return@runCommand
                    }
                    val folders = output.lineSequence().map { it.trimEnd() }
                        .filter { it.endsWith("/") && it != "./" && it != "../" }
                        .map { it.removeSuffix("/") }
                        .filter { name ->
                            try { isUserStorage(File(pickerPath, name).canonicalPath) } catch (_: Exception) { false }
                        }.toList()
                    val labels = mutableListOf<String>()
                    if (pickerPath != storageRoot) labels.add("↑  На уровень выше")
                    labels.addAll(folders.map { "📁  $it" })
                    val parentOffset = if (pickerPath != storageRoot) 1 else 0
                    AlertDialog.Builder(this).setTitle("$title\n$pickerPath")
                        .setItems(labels.toTypedArray()) { _, which ->
                            if (parentOffset == 1 && which == 0) {
                                show(File(pickerPath).parent ?: storageRoot)
                            } else {
                                val name = folders[which - parentOffset]
                                show(File(pickerPath, name).path)
                            }
                        }
                        .setPositiveButton("Выбрать эту папку") { _, _ -> callback(pickerPath) }
                        .setNegativeButton("Отмена", null)
                        .show()
                }
            }
        }
        show(pickerPath)
    }

    private fun askDestination(title: String, callback: (String) -> Unit) {
        val input = EditText(this).apply {
            setText(currentPath)
            inputType = InputType.TYPE_CLASS_TEXT
            maxLines = 1
        }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("Продолжить") { _, _ ->
                val path = input.text.toString().trim()
                if (path.isNotEmpty()) callback(path)
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun confirmDelete(paths: List<String>) {
        AlertDialog.Builder(this)
            .setTitle("Удалить безвозвратно?")
            .setMessage("Объекты будут удалены без корзины. Отменить это действие нельзя.")
            .setPositiveButton("Удалить") { _, _ ->
                runBulkOperation(paths) { path -> RadikWebFileManager.deletePermanently(path) }
            }
            .setNegativeButton("Отмена", null).show()
    }

    private fun showBulkActions() {
        val paths = selectedPaths.toList()
        if (paths.isEmpty()) {
            if (selectionMode) {
                AlertDialog.Builder(this).setMessage("Сначала выбери файлы или папки.")
                    .setPositiveButton("OK", null).show()
            } else {
                selectionMode = true
                updateSelectionLabel()
                loadDirectory()
            }
            return
        }
        val options = arrayOf("Копировать выбранное", "Переместить выбранное", "Удалить выбранное", "Снять выделение")
        AlertDialog.Builder(this).setTitle("Выбрано: ${paths.size}").setItems(options) { _, which ->
            when (which) {
                0 -> askDestination("Копировать в папку") { destination ->
                    runBulkOperation(paths) { path -> RadikWebFileManager.copy(path, destination) }
                }
                1 -> showFolderPicker("Переместить сюда") { destination ->
                    runBulkOperation(paths) { path -> RadikWebFileManager.move(path, destination) }
                }
                2 -> confirmDelete(paths)
                3 -> {
                    selectedPaths.clear()
                    selectionMode = false
                    loadDirectory()
                }
            }
        }.setNegativeButton("Отмена", null).show()
    }

    private fun runFileOperation(operation: () -> JSONObject) {
        Thread {
            val result = try { operation() } catch (error: Exception) {
                JSONObject().put("ok", false).put("message", error.message ?: "Ошибка операции")
            }
            runOnUiThread {
                Toast.makeText(this, result.optString("message", "Готово"), Toast.LENGTH_LONG).show()
                if (result.optBoolean("ok")) {
                    selectedPaths.clear()
                    selectionMode = false
                    loadDirectory()
                }
            }
        }.start()
    }

    private fun runBulkOperation(paths: List<String>, operation: (String) -> JSONObject) {
        Thread {
            var completed = 0
            var failure = ""
            for (path in paths) {
                val result = try { operation(path) } catch (error: Exception) {
                    JSONObject().put("ok", false).put("message", error.message ?: "Ошибка операции")
                }
                if (!result.optBoolean("ok")) {
                    failure = result.optString("message", "Операция не выполнена")
                    break
                }
                completed++
            }
            runOnUiThread {
                selectedPaths.clear()
                selectionMode = false
                val message = if (failure.isBlank()) "Обработано: $completed" else "Обработано: $completed из ${paths.size}. $failure"
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
                loadDirectory()
            }
        }.start()
    }

    private fun showPartitions() {
        if (!rootAvailable) {
            AlertDialog.Builder(this).setTitle("Разделы памяти")
                .setMessage("Для списка блочных устройств требуется ROOT.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        runCommand("cat /proc/mounts; echo '\\n--BLOCKS--'; ls -1A /dev/block/by-name 2>/dev/null; echo '\\n--BOOTDEVICE--'; ls -1A /dev/block/bootdevice/by-name 2>/dev/null", true) { _, output ->
            val mounts = linkedSetOf<String>()
            output.substringBefore("--BLOCKS--").lineSequence().forEach { line ->
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3) mounts.add(parts[1].replace("\\040", " "))
            }
            val blockNames = output.substringAfter("--BLOCKS--").substringBefore("--BOOTDEVICE--")
                .lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("--") }.toList()
            val bootNames = output.substringAfter("--BOOTDEVICE--").lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("--") }.toList()
            val body = buildString {
                append("ТОЧКИ МОНТИРОВАНИЯ\n")
                mounts.sorted().forEach { append("• ").append(it).append('\n') }
                append("\nРАЗДЕЛЫ /dev/block/by-name\n")
                blockNames.forEach { append("• ").append(it).append('\n') }
                append("\nРАЗДЕЛЫ bootdevice/by-name\n")
                bootNames.forEach { append("• ").append(it).append('\n') }
            }
            AlertDialog.Builder(this).setTitle("Разделы и точки монтирования")
                .setMessage(body.take(12000))
                .setPositiveButton("Открыть /dev/block") { _, _ -> navigate("/dev/block") }
                .setNegativeButton("Закрыть", null).show()
        }
    }

    private fun preview(entry: Entry) {
        if (entry.size > 16 * 1024) {
            Toast.makeText(this, "Файл больше 16 КБ: текстовый предпросмотр отключён.", Toast.LENGTH_LONG).show()
            return
        }
        if (!rootAvailable && !File(entry.path).canRead()) {
            Toast.makeText(this, "Файл недоступен без ROOT.", Toast.LENGTH_LONG).show()
            return
        }
        runCommand("head -c 16384 -- ${shellQuote(entry.path)}", useRoot = rootAvailable) { code, output ->
            if (code == 0) AlertDialog.Builder(this).setTitle(entry.name)
                .setMessage(output.ifBlank { "(пустой файл)" }.take(12000))
                .setPositiveButton("Закрыть", null).show()
            else Toast.makeText(this, "Не удалось прочитать файл.", Toast.LENGTH_LONG).show()
        }
    }

    private fun showError(value: String) {
        content.removeAllViews()
        content.addView(message(value))
        content.post { applySystemMousePointer(window.decorView) }
    }

    private fun message(value: String) = TextView(this).apply {
        text = value
        textSize = 14f
        setTextColor(secondary)
        setPadding(dp(12), dp(18), dp(12), dp(18))
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun runCommand(command: String, useRoot: Boolean, callback: (Int, String) -> Unit) {
        Thread {
            var code = -1
            var output = ""
            try {
                val args = if (useRoot) listOf("su", "0", "sh", "-c", command)
                    else listOf("sh", "-c", command)
                val process = ProcessBuilder(args).redirectErrorStream(true).start()
                val stream = ByteArrayOutputStream()
                val reader = Thread {
                    try {
                        process.inputStream.use { input ->
                            val buffer = ByteArray(4096)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                if (stream.size() < 256 * 1024) stream.write(buffer, 0, minOf(count, 256 * 1024 - stream.size()))
                            }
                        }
                    } catch (_: Exception) { }
                }
                reader.start()
                if (process.waitFor(8, TimeUnit.SECONDS)) {
                    code = process.exitValue()
                    reader.join(500)
                    output = stream.toString("UTF-8")
                } else {
                    process.destroyForcibly()
                    reader.join(200)
                    output = "Истекло время ожидания команды."
                }
            } catch (error: Exception) {
                output = error.message ?: error.javaClass.simpleName
            }
            if (!isFinishing && !isDestroyed) runOnUiThread {
                if (!isFinishing && !isDestroyed) callback(code, output)
            }
        }.start()
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> "${"%.1f".format(bytes / (1024f * 1024f))} МБ"
        bytes >= 1024L -> "${bytes / 1024L} КБ"
        else -> "$bytes Б"
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (selectionMode) {
                selectionMode = false
                selectedPaths.clear()
                loadDirectory()
            } else if (currentPath == "/") finish()
            else navigate(File(currentPath).parent ?: "/")
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            focusedEntry?.let { showEntryActions(it); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    private data class Entry(val name: String, val directory: Boolean, val path: String, val size: Long)
}
