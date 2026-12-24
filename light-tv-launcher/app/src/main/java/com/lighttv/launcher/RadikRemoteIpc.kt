package com.lighttv.launcher

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/** Private same-UID IPC. Never exported; the remote process owns the network server. */
object RadikRemoteIpc {
    private fun uri(context: Context, suffix: String) = Uri.parse("content://${context.packageName}.remote.$suffix")
    fun call(context: Context, method: String, text: String = "", submit: Boolean = false): Bundle {
        return try {
            context.contentResolver.call(uri(context, "bridge"), method, null, Bundle().apply {
                putString("text", text.take(4096)); putBoolean("submit", submit)
            }) ?: Bundle()
        } catch (_: Exception) { Bundle() }
    }
    fun deliver(context: Context, method: String, text: String, submit: Boolean = false): Boolean =
        call(context, method, text, submit).getBoolean("ok")
    fun execute(context: Context, command: String, root: Boolean): Boolean = try {
        context.contentResolver.call(uri(context, "bridge"), "terminalExecute", null, Bundle().apply {
            putString("command", command.take(4096))
            putBoolean("root", root)
        })?.getBoolean("ok") == true
    } catch (_: Exception) { false }
    fun status(context: Context): Bundle = try {
        context.contentResolver.call(uri(context, "status"), "status", null, null) ?: Bundle()
    } catch (_: Exception) { Bundle() }
}
abstract class RadikPrivateProvider : ContentProvider() {
    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
class RadikRemoteStatusProvider : RadikPrivateProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply {
        if (method == "status") {
            putBoolean("ready", RadikControlService.serverReady)
            putString("url", RadikControlService.serverUrl)
        }
    }
}
class RadikUiBridgeProvider : RadikPrivateProvider() {
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply {
        val text = extras?.getString("text").orEmpty()
        when (method) {
            "terminalState" -> {
                putBoolean("active", RadikTerminalBridge.active)
                putBoolean("running", RadikTerminalExecutionService.isRunning)
                putString("input", RadikTerminalBridge.inputText)
                putString("output", RadikTerminalBridge.outputText.takeLast(24000))
                putLong("revision", RadikTerminalBridge.outputRevision)
            }
            "terminalClearHistory" -> {
                try {
                    val appContext = requireNotNull(context)
                    appContext.getSharedPreferences("radik_terminal", Context.MODE_PRIVATE)
                        .edit().remove("command_history").putString("terminal_output", "").apply()
                    RadikTerminalBridge.clearOutputSession()
                    putBoolean("ok", true)
                } catch (error: Exception) {
                    putBoolean("ok", false)
                    putString("error", error.message ?: error.javaClass.simpleName)
                }
            }
            "terminalExecute" -> {
                val command = extras?.getString("command").orEmpty().trim()
                val root = extras?.getBoolean("root") == true
                if (command.isNotBlank() && command.length <= 4096) {
                    try {
                        RadikTerminalExecutionService.start(requireNotNull(context), command, root)
                        putBoolean("ok", true)
                        putBoolean("running", true)
                    } catch (error: Exception) {
                        putBoolean("ok", false)
                        putString("error", error.message ?: error.javaClass.simpleName)
                    }
                } else {
                    putBoolean("ok", false)
                    putString("error", "Пустая или слишком длинная команда")
                }
            }
            "terminalInput" -> putBoolean("ok", RadikTerminalBridge.receiveRemoteInput(text, extras?.getBoolean("submit") == true))
            "update" -> putBoolean("ok", RadiqKeyboardService.updateRemoteText(text))
            "finish" -> putBoolean("ok", RadiqKeyboardService.finishRemoteText())
            "commit" -> putBoolean("ok", RadiqKeyboardService.submitRemoteText(text))
        }
    }
}
