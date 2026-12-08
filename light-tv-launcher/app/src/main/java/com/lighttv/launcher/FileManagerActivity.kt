package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Lightweight, read-only browser for user storage, mounted system paths and block-device names.
 * No write, delete, rename, remount or partition commands are exposed by this screen.
 */
class FileManagerActivity : Activity() {
    private val bg = Color.rgb(12, 18, 26)
    private val surface = Color.rgb(0, 120, 215)
    private val tileAlt = Color.rgb(0, 150, 136)
    private val white = Color.WHITE
    private val muted = Color.rgb(190, 205, 218)
    private val maxEntries = 350
    private var currentPath = "/"
    private var rootAvailable = false
    private lateinit var content: LinearLayout
    private lateinit var pathLabel: TextView
    private lateinit var rootLabel: TextView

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
            rootLabel.text = if (rootAvailable) "ROOT активен · системные каталоги доступны только для чтения"
                else "Обычные права · часть системных каталогов будет недоступна"
            loadDirectory()
        }
    }

    private fun renderShell() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 14, 22, 12)
            setBackgroundColor(bg)
        }
        root.addView(TextView(this).apply {
            text = "ПРОВОДНИК"
            textSize = 25f
            setTextColor(white)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        rootLabel = TextView(this).apply {
            text = "Проверка ROOT…"
            textSize = 12f
            setTextColor(muted)
            setPadding(0, 3, 0, 8)
        }
        root.addView(rootLabel)
        pathLabel = TextView(this).apply {
            text = currentPath
            textSize = 14f
            setTextColor(white)
            setPadding(12, 10, 12, 10)
            setBackgroundColor(Color.rgb(32, 43, 55))
            maxLines = 2
        }
        root.addView(pathLabel)
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addAction(actions, "Вверх", surface) { navigate(File(currentPath).parent ?: "/") }
        addAction(actions, "Разделы", tileAlt) { showPartitions() }
        addAction(actions, "Обновить", surface) { loadDirectory() }
        addAction(actions, "Закрыть", Color.rgb(75, 85, 95)) { finish() }
        root.addView(actions)
        root.addView(TextView(this).apply {
            text = "БЫСТРЫЙ ДОСТУП"
            textSize = 10f
            letterSpacing = 0.12f
            setTextColor(Color.rgb(0, 190, 210))
            setPadding(2, 8, 2, 3)
        })
        val shortcuts = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("/storage", "/system", "/vendor", "/data", "/product", "/odm").forEachIndexed { index, path ->
            addAction(shortcuts, path.removePrefix("/"), if (index % 2 == 0) surface else tileAlt) { navigate(path) }
        }
        root.addView(shortcuts)
        val scroll = ScrollView(this)
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, 6, 0, 6) }
        scroll.addView(content)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(TextView(this).apply {
            text = "Только чтение · предпросмотр текста до 16 КБ · миниатюры и фоновые сканирования отключены"
            textSize = 11f
            setTextColor(muted)
            setPadding(0, 7, 0, 0)
        })
        setContentView(root)
    }

    private fun addAction(parent: LinearLayout, label: String, color: Int, action: () -> Unit) {
        parent.addView(Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            setTextColor(white)
            background = tile(color)
            setOnFocusChangeListener { view, focused -> view.background = tile(if (focused) Color.rgb(20, 85, 125) else color) }
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(0, 44, 1f).apply { setMargins(3, 3, 3, 3) })
    }

    private fun tile(color: Int) = android.graphics.drawable.GradientDrawable().apply {
        setColor(color)
        cornerRadius = 2f
    }

    private fun navigate(path: String) {
        currentPath = File(path).absoluteFile.toPath().normalize().toString()
        pathLabel.text = currentPath
        loadDirectory()
    }

    private fun loadDirectory() {
        if (!::content.isInitialized) return
        pathLabel.text = currentPath
        content.removeAllViews()
        content.addView(message("Загрузка каталога…"))
        val path = currentPath
        if (!rootAvailable) {
            val local = try { File(path).listFiles()?.take(maxEntries) } catch (_: Exception) { null }
            if (local != null) {
                showEntries(local.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                    .map { Entry(it.name, it.isDirectory, it.absolutePath, it.length()) })
            } else {
                showError("Нет доступа к каталогу. Для защищённых путей нужен ROOT.")
            }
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
                        Entry(name, directory, if (path == "/") "/$name" else "$path/$name", 0L)
                    }
                    .sortedWith(compareBy<Entry> { !it.directory }.thenBy { it.name.lowercase() })
                    .toList()
                showEntries(entries)
            }
        }
    }

    private fun showPartitions() {
        if (!rootAvailable) {
            AlertDialog.Builder(this).setTitle("Разделы памяти")
                .setMessage("Для списка блочных устройств требуется ROOT.")
                .setPositiveButton("Закрыть", null).show()
            return
        }
        runCommand("cat /proc/mounts; echo '\n--BLOCKS--'; ls -1A /dev/block/by-name 2>/dev/null; echo '\n--BOOTDEVICE--'; ls -1A /dev/block/bootdevice/by-name 2>/dev/null", true) { _, output ->
            val mounts = linkedSetOf<String>()
            output.substringBefore("--BLOCKS--").lineSequence().forEach { line ->
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3) mounts.add(parts[1].replace("\\040", " "))
            }
            val blockNames = output.substringAfter("--BLOCKS--").substringBefore("--BOOTDEVICE--")
                .lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("--") }.toList()
            val bootNames = output.substringAfter("--BOOTDEVICE--").lineSequence()
                .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("--") }.toList()
            val paths = linkedSetOf<String>()
            paths.addAll(mounts)
            if (blockNames.isNotEmpty()) paths.add("/dev/block/by-name")
            if (bootNames.isNotEmpty()) paths.add("/dev/block/bootdevice/by-name")
            paths.addAll(listOf("/dev/block", "/proc/partitions", "/sys/class/block"))
            val body = buildString {
                append("ТОЧКИ МОНТИРОВАНИЯ\n")
                mounts.sorted().forEach { append("• ").append(it).append('\n') }
                append("\nРАЗДЕЛЫ /dev/block/by-name\n")
                blockNames.forEach { append("• ").append(it).append('\n') }
                append("\nРАЗДЕЛЫ bootdevice/by-name\n")
                bootNames.forEach { append("• ").append(it).append('\n') }
                append("\nНажми «Открыть» для просмотра каталогов.")
            }
            AlertDialog.Builder(this).setTitle("Разделы и точки монтирования")
                .setMessage(body.take(12000))
                .setPositiveButton("Открыть /dev/block") { _, _ -> navigate("/dev/block") }
                .setNegativeButton("Закрыть", null).show()
        }
    }

    private fun showEntries(entries: List<Entry>) {
        content.removeAllViews()
        if (entries.isEmpty()) {
            content.addView(message("Каталог пуст, недоступен или не содержит отображаемых записей."))
            return
        }
        entries.forEach { entry ->
            val button = Button(this).apply {
                val size = if (entry.size > 0) "  ·  ${formatSize(entry.size)}" else ""
                text = (if (entry.directory) "▰  " else "▪  ") + entry.name + if (entry.directory) "/" else size
                textSize = 13f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                isAllCaps = false
                setTextColor(white)
                background = tile(Color.rgb(26, 38, 51))
                setOnFocusChangeListener { view, focused ->
                    view.background = tile(if (focused) Color.rgb(0, 94, 160) else Color.rgb(26, 38, 51))
                }
                setOnClickListener {
                    if (entry.directory) {
                        navigate(entry.path)
                    } else if (entry.name.endsWith(".apk", true)) {
                        Toast.makeText(this@FileManagerActivity, "Подготовка APK…", Toast.LENGTH_SHORT).show()
                        ApkTransferManager.requestInstallFile(this@FileManagerActivity, File(entry.path)) { result ->
                            if (!isFinishing) Toast.makeText(this@FileManagerActivity, result, Toast.LENGTH_LONG).show()
                        }
                    } else {
                        preview(entry)
                    }
                }
            }
            content.addView(button, LinearLayout.LayoutParams(-1, 46).apply { setMargins(0, 2, 0, 2) })
        }
        if (entries.size >= maxEntries) content.addView(message("Показаны первые $maxEntries записей для экономии памяти."))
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
    }

    private fun message(value: String) = TextView(this).apply {
        text = value
        textSize = 14f
        setTextColor(muted)
        setPadding(12, 18, 12, 18)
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
            if (currentPath == "/") finish() else navigate(File(currentPath).parent ?: "/")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private data class Entry(val name: String, val directory: Boolean, val path: String, val size: Long)
}
