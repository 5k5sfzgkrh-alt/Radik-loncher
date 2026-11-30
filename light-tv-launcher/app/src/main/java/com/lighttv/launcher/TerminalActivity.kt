package com.lighttv.launcher

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.concurrent.TimeUnit

/** Explicit, user-driven shell for diagnostics. */
class TerminalActivity : Activity() {
    private val bg = Color.rgb(9, 15, 22)
    private val panel = Color.rgb(18, 27, 36)
    private val textColor = Color.rgb(220, 240, 230)
    private val accent = Color.rgb(70, 218, 211)
    private lateinit var output: TextView
    private lateinit var input: EditText
    private lateinit var runButton: Button
    private var workingDirectory = "/"
    private var rootReady = false
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = bg
        window.navigationBarColor = bg
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(22, 16, 22, 14)
            setBackgroundColor(bg)
        }
        root.addView(TextView(this).apply {
            text = "ТЕРМИНАЛ"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        root.addView(TextView(this).apply {
            text = "Команды выполняются только после нажатия «Выполнить». ROOT используется через su 0."
            textSize = 12f
            setTextColor(accent)
            setPadding(0, 4, 0, 8)
        })
        output = TextView(this).apply {
            text = "Проверка доступа ROOT…\n"
            textSize = 13f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(textColor)
            setPadding(12, 12, 12, 12)
            setTextIsSelectable(true)
            setBackgroundColor(panel)
        }
        val scroll = ScrollView(this).apply { isFillViewport = true }
        scroll.addView(output)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        input = EditText(this).apply {
            hint = "Введите команду, например: cat /proc/driver/rtc"
            setSingleLine(true)
            textSize = 15f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(12, 8, 12, 8)
            setOnEditorActionListener { _, actionId, event ->
                if (actionId == EditorInfo.IME_ACTION_GO || (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)) {
                    executeInput()
                    true
                } else false
            }
        }
        root.addView(input, LinearLayout.LayoutParams(-1, 54))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        runButton = Button(this).apply {
            text = "Выполнить"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.rgb(0, 105, 125))
            isEnabled = false
            setOnClickListener { executeInput() }
        }
        actions.addView(runButton, LinearLayout.LayoutParams(0, 50, 2f))
        actions.addView(Button(this).apply {
            text = "Очистить"
            isAllCaps = false
            setOnClickListener { output.text = "" }
        }, LinearLayout.LayoutParams(0, 50, 1f))
        actions.addView(Button(this).apply {
            text = "Назад"
            isAllCaps = false
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(0, 50, 1f))
        root.addView(actions)
        root.addView(TextView(this).apply {
            text = "Каталог: $workingDirectory\nВнимание: ROOT-команды могут менять систему. Для диагностики используй только команды, назначение которых понятно."
            textSize = 11f
            setTextColor(Color.LTGRAY)
            setPadding(0, 6, 0, 0)
        })
        setContentView(root)
        verifyRoot()
    }

    private fun verifyRoot() {
        runShell("id") { code, result ->
            rootReady = code == 0 && result.contains("uid=0")
            append("\n" + result.trim() + "\n")
            if (rootReady) {
                append("ROOT подтверждён. Текущий каталог: $workingDirectory\n")
                runButton.isEnabled = true
            } else {
                append("ROOT не подтверждён. Терминал не будет выполнять команды.\n")
                Toast.makeText(this, "ROOT недоступен", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun executeInput() {
        if (!rootReady || busy) return
        val command = input.text.toString().trim()
        if (command.isBlank()) return
        input.setText("")
        append("\n\\$ $command\n")
        if (command == "clear") { output.text = ""; return }
        if (command == "exit") { finish(); return }
        if (command == "pwd") { append("$workingDirectory\n"); return }
        if (command == "cd" || command.startsWith("cd ")) {
            val argument = command.removePrefix("cd").trim().trim('"', '\'')
            val target = try {
                if (argument.isBlank()) "/" else File(if (argument.startsWith("/")) argument else "$workingDirectory/$argument").canonicalPath
            } catch (_: Exception) { "" }
            if (target.isNotBlank() && File(target).isDirectory) {
                workingDirectory = target
                append("$workingDirectory\n")
            } else append("cd: каталог не найден или недоступен\n")
            return
        }
        busy = true
        runButton.isEnabled = false
        val fullCommand = "cd " + quote(workingDirectory) + " && " + command
        runShell(fullCommand) { code, result ->
            append(result.ifBlank { "(нет вывода)" } + "\n[код завершения: $code]\n")
            busy = false
            runButton.isEnabled = rootReady
            input.requestFocus()
        }
    }

    private fun runShell(command: String, callback: (Int, String) -> Unit) {
        Thread {
            var code = -1
            var result = ""
            var process: Process? = null
            try {
                val proc = ProcessBuilder("su", "0", "sh", "-c", command).redirectErrorStream(true).start()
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
                    result = "Команда остановлена: превышено ограничение 30 секунд."
                }
            } catch (e: Exception) {
                result = "${e.javaClass.simpleName}: ${e.message ?: "ошибка запуска"}"
                process?.destroyForcibly()
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) callback(code, result)
            }
        }.start()
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private fun append(value: String) {
        output.append(value)
        (output.parent as? ScrollView)?.post { (output.parent as? ScrollView)?.fullScroll(View.FOCUS_DOWN) }
    }
}
