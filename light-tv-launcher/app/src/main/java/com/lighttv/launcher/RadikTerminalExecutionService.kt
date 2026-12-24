package com.lighttv.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Executes user-submitted terminal commands independently of TerminalActivity.
 * The foreground service remains alive while a command runs; closing the UI only
 * detaches the display and never interrupts the shell process.
 */
class RadikTerminalExecutionService : Service() {
    @Volatile private var currentProcess: Process? = null
    @Volatile private var latestStartId: Int = 0
    @Volatile private var foregroundStarted = false
    private val pendingJobs = AtomicInteger(0)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "radik-terminal-executor")
    }
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val saved = getSharedPreferences("radik_terminal", MODE_PRIVATE)
            .getString("terminal_output", "").orEmpty()
        if (saved.isNotEmpty()) RadikTerminalBridge.updateOutputFromTv(saved)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        when (intent?.action) {
            ACTION_STOP -> {
                currentProcess?.destroyForcibly()
                executor.shutdownNow()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RUN -> {
                val command = intent.getStringExtra(EXTRA_COMMAND).orEmpty()
                val directory = intent.getStringExtra(EXTRA_DIRECTORY).orEmpty().ifBlank { "/" }
                val useRoot = intent.getBooleanExtra(EXTRA_ROOT, false)
                if (command.isBlank()) {
                    stopIfIdle(startId)
                    return START_NOT_STICKY
                }
                try {
                    if (!foregroundStarted) {
                        val notification = buildNotification()
                        if (Build.VERSION.SDK_INT >= 34) {
                            startForeground(
                                NOTIFICATION_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                            )
                        } else {
                            startForeground(NOTIFICATION_ID, notification)
                        }
                        foregroundStarted = true
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Unable to enter foreground state", error)
                    stopSelf(startId)
                    return START_NOT_STICKY
                }

                pendingJobs.incrementAndGet()
                isRunning = true
                val outputSession = RadikTerminalBridge.outputSessionId
                executor.execute {
                    execute(command, directory, useRoot, outputSession)
                    if (pendingJobs.decrementAndGet() == 0) {
                        isRunning = false
                        mainHandler.post { stopIfIdle(latestStartId) }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun execute(command: String, directory: String, useRoot: Boolean, outputSession: Long) {
        var exitCode = -1
        try {
            val args = if (useRoot) listOf("su", "0", "sh", "-c", command)
                else listOf("sh", "-c", command)
            val workingDir = File(directory).let { if (it.isDirectory) it else File("/") }
            val process = ProcessBuilder(args)
                .directory(workingDir)
                .redirectErrorStream(true)
                .start()
            currentProcess = process
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    appendOutput(line + "\n", outputSession)
                }
            }
            exitCode = process.waitFor()
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            appendOutput("[Выполнение прервано.]\n", outputSession)
        } catch (error: Exception) {
            appendOutput("[ОШИБКА: ${error.javaClass.simpleName}: ${error.message ?: "не удалось запустить команду"}]\n", outputSession)
        } finally {
            currentProcess = null
            appendOutput("[код завершения: ${exitCode}]\n", outputSession)
        }
    }

    private fun appendOutput(value: String, outputSession: Long) {
        // Ignore output from commands started before the user cleared the session.
        synchronized(RadikTerminalBridge) {
            if (outputSession != RadikTerminalBridge.outputSessionId) return
            val combined = (RadikTerminalBridge.outputText + value).takeLast(MAX_OUTPUT_CHARS)
            RadikTerminalBridge.updateOutputFromTv(combined)
            getSharedPreferences("radik_terminal", MODE_PRIVATE).edit()
                .putString("terminal_output", combined).apply()
        }
    }

    private fun stopIfIdle(startId: Int) {
        if (pendingJobs.get() == 0) {
            if (foregroundStarted) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                foregroundStarted = false
            }
            stopSelfResult(startId)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Radik — выполнение команд",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Показывает, что команда терминала продолжает работать в фоне"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, RadikTerminalExecutionService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this, 901, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openIntent = Intent(this, TerminalActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this, 902, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Radik — терминал работает")
            .setContentText("Команда выполняется независимо от окна терминала")
            .setContentIntent(openPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Остановить", stopPending).build())
            .build()
    }

    override fun onDestroy() {
        currentProcess?.destroyForcibly()
        executor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        @Volatile var isRunning: Boolean = false
            private set
        private const val TAG = "RadikTerminalService"
        private const val CHANNEL_ID = "radik_terminal_execution"
        private const val NOTIFICATION_ID = 2403
        private const val ACTION_RUN = "com.radik.ios.tv.terminal.RUN"
        private const val ACTION_STOP = "com.radik.ios.tv.terminal.STOP"
        private const val EXTRA_COMMAND = "command"
        private const val EXTRA_DIRECTORY = "directory"
        private const val EXTRA_ROOT = "root"
        private const val MAX_OUTPUT_CHARS = 80000

        fun start(context: Context, command: String, useRoot: Boolean) {
            val intent = Intent(context, RadikTerminalExecutionService::class.java).apply {
                action = ACTION_RUN
                putExtra(EXTRA_COMMAND, command)
                putExtra(EXTRA_DIRECTORY, "/")
                putExtra(EXTRA_ROOT, useRoot)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
