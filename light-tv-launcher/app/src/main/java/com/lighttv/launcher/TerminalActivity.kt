package com.lighttv.launcher

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * On-device Android shell. This does not start an ADB client or expose a network
 * endpoint: it runs the TV's own /system/bin/sh, optionally through su.
 */
class TerminalActivity : Activity() {
    private val bg get() = RadikThemeManager.pageBackground(this)
    private val panel = RadikMetroTheme.surface
    private val textColor get() = RadikMetroTheme.text
    private val accent: Int by lazy { RadikMetroTheme.accent(this) }
    private val history = mutableListOf<String>()
    private lateinit var output: TextView
    private lateinit var input: EditText
    private lateinit var runButton: Button
    private lateinit var rootButton: Button
    private var workingDirectory = "/"
    private var rootAvailable = false
    private var rootMode = false
    private var busy = false
    private var historyPosition = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        loadHistory()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(14), dp(22), dp(14))
            setBackgroundColor(bg)
        }
        root.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(12))
            addView(TextView(this@TerminalActivity).apply {
                text = "ТЕРМИНАЛ"
                textSize = 24f
                setTextColor(textColor)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                letterSpacing = 0.06f
            })
            addView(TextView(this@TerminalActivity).apply {
                text = "СИСТЕМНАЯ КОНСОЛЬ • RADIK"
                textSize = 10f
                setTextColor(RadikMetroTheme.secondaryText)
                letterSpacing = 0.12f
                setPadding(0, dp(3), 0, 0)
            })
        })
        val toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, 0, 0, dp(10)) }
        rootButton = makeButton("ROOT: ВЫКЛ", Color.rgb(74, 83, 94)) { requestRootMode() }
        rootButton.isEnabled = false
        toolbar.addView(rootButton, LinearLayout.LayoutParams(0, dp(46), 1.2f))
        toolbar.addView(makeButton("ИСТОРИЯ ↑", Color.rgb(45, 70, 86)) { showPreviousCommand() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        toolbar.addView(makeButton("ИСТОРИЯ ↓", Color.rgb(45, 70, 86)) { showNextCommand() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        toolbar.addView(makeButton("КОПИРОВАТЬ", Color.rgb(0, 105, 125)) { copyOutput() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        toolbar.addView(makeButton("СТЕРЕТЬ ИСТОРИЮ", Color.rgb(125, 62, 62)) { clearHistory() },
            LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(toolbar)

        output = TextView(this).apply {
            text = getSharedPreferences("radik_terminal", MODE_PRIVATE)
                .getString("terminal_output", "Проверка shell и ROOT…\n") ?: "Проверка shell и ROOT…\n"
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(textColor)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
            background = RadikMetroTheme.glassCard(this@TerminalActivity, accent)
        }
        val outputScroll = ScrollView(this).apply {
            isFillViewport = true
            isFocusable = false
        }
        outputScroll.addView(output)
        root.addView(outputScroll, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            setMargins(0, 0, 0, dp(10))
        })

        val shortcuts = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
        }
        val shortcutRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "id" to "id",
            "getprop" to "getprop",
            "ПАМЯТЬ" to "cat /proc/meminfo",
            "CPU" to "cat /proc/cpuinfo",
            "ДИСКИ" to "df -h",
            "ПАКЕТЫ" to "pm list packages -3",
            "ПЛАТА" to "getprop ro.board.platform"
        ).forEach { (label, command) ->
            shortcutRow.addView(makeButton(label, Color.rgb(35, 83, 100)) {
                input.setText(command)
                input.setSelection(input.text.length)
                executeInput()
            }, LinearLayout.LayoutParams(-2, dp(42)).apply { setMargins(0, 4, 6, 4) })
        }
        shortcuts.addView(shortcutRow)
        root.addView(shortcuts, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(0, 0, 0, dp(8))
        })

        input = EditText(this).apply {
            hint = "Введите команду…"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(16), dp(5), dp(16), dp(5))
            background = RadikMetroTheme.glassCard(this@TerminalActivity, accent)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
                ) {
                    executeInput()
                    true
                } else false
            }
        }
        root.addView(input, LinearLayout.LayoutParams(-1, dp(54)).apply {
            setMargins(0, 0, 0, dp(8))
        })

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runButton = makeButton("ВЫПОЛНИТЬ  ▶", Color.rgb(0, 105, 125)) { executeInput() }
        actions.addView(runButton, LinearLayout.LayoutParams(0, 50, 2f))
        actions.addView(makeButton("ОЧИСТИТЬ", Color.rgb(70, 70, 70)) {
            output.text = ""
            RadikTerminalBridge.updateOutputFromTv("")
            getSharedPreferences("radik_terminal", MODE_PRIVATE).edit().putString("terminal_output", "").apply()
        },
            LinearLayout.LayoutParams(0, 50, 1f))
        actions.addView(makeButton("НАЗАД", Color.rgb(70, 70, 70)) { finish() },
            LinearLayout.LayoutParams(0, 50, 1f))
        root.addView(actions, LinearLayout.LayoutParams(-1, dp(52)))
        setContentView(root)
        if (RadikTerminalBridge.inputText.isNotEmpty()) {
            input.setText(RadikTerminalBridge.inputText)
            input.setSelection(input.text.length)
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                RadikTerminalBridge.updateInputFromTv(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
        RadikTerminalBridge.updateOutputFromTv(output.text.toString())
        verifyShellAndRoot()
    }

    override fun onStart() {
        super.onStart()
        val latestRemoteInput = RadikTerminalBridge.inputText
        if (input.text.toString() != latestRemoteInput) {
            input.setText(latestRemoteInput)
            input.setSelection(input.text.length)
        }
        RadikTerminalBridge.attach { text, submit ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    if (input.text.toString() != text) {
                        input.setText(text)
                        input.setSelection(input.text.length)
                    }
                    if (submit) executeInput()
                }
            }
        }
        RadikTerminalBridge.attachOutput { latest ->
            runOnUiThread {
                if (!isFinishing && !isDestroyed && output.text.toString() != latest) {
                    output.text = latest
                    (output.parent as? ScrollView)?.post { (output.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) }
                }
            }
        }
        if (output.text.toString() != RadikTerminalBridge.outputText &&
            RadikTerminalBridge.outputText.isNotEmpty()) {
            output.text = RadikTerminalBridge.outputText
        }
    }

    override fun onStop() {
        RadikTerminalBridge.detach()
        RadikTerminalBridge.detachOutput()
        super.onStop()
    }

    private fun makeButton(label: String, color: Int, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        minHeight = 0
        setTextColor(Color.WHITE)
        backgroundTintList = null
        background = RadikMetroTheme.tile(this@TerminalActivity, color)
        stateListAnimator = null
        isFocusable = true
        isFocusableInTouchMode = false
        setOnFocusChangeListener { view, focused ->
            view.background = RadikMetroTheme.tile(this@TerminalActivity, if (color == RadikMetroTheme.blue) accent else color, focused)
            view.foreground = if (focused) RadikMetroTheme.focusOutline(this@TerminalActivity, accent) else null
            view.alpha = if (focused) 1f else 0.92f
            view.scaleX = if (focused) 1.025f else 1f
            view.scaleY = if (focused) 1.025f else 1f
            view.elevation = if (focused) dp(5).toFloat() else 0f
        }
        setOnClickListener { action() }
    }

    private fun verifyShellAndRoot() {
        runShell("id", false) { shellCode, shellResult ->
            if (shellCode == 0) append("ОБЫЧНЫЙ SHELL: ДОСТУПЕН\n$shellResult")
            else append("ОШИБКА: обычный shell недоступен ($shellCode)\n$shellResult")
            runShell("id", true) { rootCode, rootResult ->
                rootAvailable = rootCode == 0 && rootResult.contains("uid=0")
                rootButton.isEnabled = rootAvailable
                rootButton.alpha = if (rootAvailable) 1f else 0.45f
                append(if (rootAvailable) "ROOT: подтверждён. По умолчанию выключен.\n"
                    else "ROOT: не обнаружен. Обычный shell остаётся доступен.\n")
            }
        }
    }

    private fun requestRootMode() {
        if (!rootAvailable || busy) return
        if (!rootMode) {
            AlertDialog.Builder(this)
                .setTitle("Включить ROOT shell?")
                .setMessage("Команды получат права суперпользователя и смогут изменять системные файлы и настройки. Опасные команды всё равно будут требовать отдельного подтверждения.")
                .setPositiveButton("Включить ROOT") { _, _ ->
                    rootMode = true
                    rootButton.text = "ROOT: ВКЛ"
                    rootButton.background = RadikMetroTheme.tile(this@TerminalActivity, RadikMetroTheme.red, true)
                    append("\n[ROOT SHELL ВКЛЮЧЁН]\n")
                }
                .setNegativeButton("Отмена", null)
                .show()
        } else {
            rootMode = false
            rootButton.text = "ROOT: ВЫКЛ"
            rootButton.background = RadikMetroTheme.tile(this@TerminalActivity, Color.rgb(74, 83, 94))
            append("\n[ROOT SHELL ВЫКЛЮЧЁН]\n")
        }
    }

    private fun executeInput() {
        if (busy) return
        val command = input.text.toString().trim()
        if (command.isBlank()) return
        input.setText("")
        rememberCommand(command)
        append("\n${if (rootMode) "root" else "shell"}@$workingDirectory$ $command\n")

        when {
            command == "clear" -> {
                output.text = ""
                RadikTerminalBridge.updateOutputFromTv("")
                getSharedPreferences("radik_terminal", MODE_PRIVATE).edit().putString("terminal_output", "").apply()
                return
            }
            command == "exit" -> { finish(); return }
            command == "pwd" -> { append("$workingDirectory\n"); return }
            command == "cd" || command.startsWith("cd ") -> {
                val argument = command.removePrefix("cd").trim().trim('"', '\'')
                val target = try {
                    if (argument.isBlank()) "/" else File(
                        if (argument.startsWith("/")) argument else "$workingDirectory/$argument"
                    ).canonicalPath
                } catch (_: Exception) { "" }
                if (target.isNotBlank() && File(target).isDirectory) {
                    workingDirectory = target
                    append("$workingDirectory\n")
                } else append("cd: каталог не найден\n")
                return
            }
        }

        val dangerousReason = dangerousCommandReason(command)
        if (dangerousReason != null) {
            AlertDialog.Builder(this)
                .setTitle("Подтверждение команды")
                .setMessage("$dangerousReason\n\nКоманда:\n$command\n\nРежим: ${if (rootMode) "ROOT" else "обычный shell"}\n\nВыполнить именно эту команду?")
                .setPositiveButton("Выполнить") { _, _ -> runCommand(command) }
                .setNegativeButton("Отмена") { _, _ -> append("[Команда отменена пользователем]\n") }
                .show()
        } else runCommand(command)
    }

    private fun dangerousCommandReason(command: String): String? {
        val c = command.lowercase()
        val markers = listOf(
            "rm ", "rm\t", "reboot", "shutdown", "poweroff", "dd ", "flash", "erase",
            "wipe", "format", "mkfs", "mount ", "umount", "setprop", "pm disable",
            "pm uninstall", "pm clear", "settings put", "svc power", "kill ", "killall",
            "chmod ", "chown ", "mv ", ">/dev/block", "of=/dev/", "if=/dev/"
        )
        return if (markers.any { c.contains(it) }) {
            "Команда может удалить данные, изменить системные параметры, остановить телевизор или повлиять на загрузку системы."
        } else null
    }

    private fun runCommand(command: String) {
        val fullCommand = "cd " + quote(workingDirectory) + " && " + command
        try {
            RadikTerminalExecutionService.start(this, fullCommand, rootMode)
            append("[Команда передана фоновой службе. Окно терминала можно закрыть. Вывод сохранится.]\n")
        } catch (error: Exception) {
            append("[ОШИБКА ЗАПУСКА ФОНОВОЙ СЛУЖБЫ: ${error.message ?: error.javaClass.simpleName}]\n")
        }
        busy = false
        runButton.isEnabled = true
        input.requestFocus()
    }

    private fun clearHistory() {
        AlertDialog.Builder(this)
            .setTitle("Стереть историю команд?")
            .setMessage("Будет удалён только список ранее введённых команд. Файлы, настройки и вывод терминала не затрагиваются.")
            .setPositiveButton("Стереть") { _, _ ->
                history.clear()
                historyPosition = 0
                getSharedPreferences("radik_terminal", MODE_PRIVATE).edit()
                    .remove("command_history").apply()
                input.setText("")
                append("[История введённых команд очищена.]\n")
                Toast.makeText(this, "История команд стёрта", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun runShell(command: String, useRoot: Boolean = false, callback: (Int, String) -> Unit) {
        Thread({
            var code = -1
            var result = ""
            var process: Process? = null
            try {
                val args = if (useRoot) listOf("su", "0", "sh", "-c", command)
                    else listOf("sh", "-c", command)
                val proc = ProcessBuilder(*args.toTypedArray()).redirectErrorStream(true).start()
                process = proc
                val buffer = StringBuilder()
                val reader = Thread {
                    try {
                        proc.inputStream.bufferedReader().useLines { lines ->
                            lines.forEach { line -> buffer.append(line).append('\n') }
                        }
                    } catch (_: Exception) { }
                }
                reader.start()
                if (proc.waitFor(30, TimeUnit.SECONDS)) {
                    code = proc.exitValue()
                    reader.join(1500)
                    result = buffer.toString().take(24000)
                } else {
                    proc.destroyForcibly()
                    code = 124
                    result = "Команда остановлена: превышено ограничение 30 секунд."
                }
            } catch (e: Exception) {
                result = "${e.javaClass.simpleName}: ${e.message ?: "ошибка запуска"}"
                process?.destroyForcibly()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) callback(code, result)
            }
        }, "radik-terminal-shell").start()
    }

    private fun rememberCommand(command: String) {
        if (history.lastOrNull() != command) history.add(command)
        while (history.size > 50) history.removeAt(0)
        historyPosition = history.size
        val json = JSONArray()
        history.forEach { json.put(it) }
        getSharedPreferences("radik_terminal", MODE_PRIVATE).edit()
            .putString("command_history", json.toString()).apply()
    }

    private fun loadHistory() {
        try {
            val raw = getSharedPreferences("radik_terminal", MODE_PRIVATE)
                .getString("command_history", "[]") ?: "[]"
            val json = JSONArray(raw)
            for (i in 0 until json.length()) history.add(json.optString(i))
        } catch (_: Exception) { history.clear() }
        historyPosition = history.size
    }

    private fun showPreviousCommand() {
        if (history.isEmpty()) return
        historyPosition = (historyPosition - 1).coerceAtLeast(0)
        input.setText(history[historyPosition])
        input.setSelection(input.text.length)
        input.requestFocus()
    }

    private fun showNextCommand() {
        if (history.isEmpty()) return
        historyPosition = (historyPosition + 1).coerceAtMost(history.size)
        input.setText(if (historyPosition == history.size) "" else history[historyPosition])
        input.setSelection(input.text.length)
        input.requestFocus()
    }

    private fun copyOutput() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Radik terminal output", output.text))
        Toast.makeText(this, "Вывод скопирован", Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun append(value: String) {
        val combined = output.text.toString() + value
        output.text = if (combined.length > 80000) combined.takeLast(80000) else combined
        RadikTerminalBridge.updateOutputFromTv(output.text.toString())
        getSharedPreferences("radik_terminal", MODE_PRIVATE).edit()
            .putString("terminal_output", output.text.toString()).apply()
        val parent = output.parent as? ScrollView
        parent?.post { parent.fullScroll(View.FOCUS_DOWN) }
    }
}
