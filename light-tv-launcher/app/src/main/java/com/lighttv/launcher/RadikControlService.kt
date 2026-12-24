package com.lighttv.launcher

import com.radik.assistant.AssistantIntent
import com.radik.assistant.AssistantIntentParser
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import java.util.Locale
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import android.os.PowerManager
import android.provider.Settings
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.WindowManager
import android.view.View
import android.widget.FrameLayout
import android.net.wifi.WifiManager
import android.webkit.MimeTypeMap
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Base64
import org.json.JSONObject

/**
 * Foreground, local-network-only remote server. It deliberately outlives the QR Activity,
 * so returning to the launcher home screen does not disconnect the paired iPhone.
 */
class RadikControlService : Service() {
    private data class PendingAssistantCommand(val intent: AssistantIntent, val resolvedPackage: String?, val expiresAt: Long)
    private val assistantParser = AssistantIntentParser()
    private val pendingAssistantCommands = ConcurrentHashMap<String, PendingAssistantCommand>()
    @Volatile private var assistantTts: TextToSpeech? = null
    @Volatile private var assistantTtsReady = false
    @Volatile private var assistantTtsInitializing = false
    @Volatile private var pendingAssistantSpeech: String? = null
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var token: String = ""
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiWakeLock: WifiManager.WifiLock? = null
    private var displayPowerReceiverRegistered = false
    private val displayPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    remoteSleeping = true
                    mainHandler.removeCallbacks(releaseWakeLocksTask)
                    acquireRemoteWakeLocks()
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (softStandbyActive) {
                        hideSoftStandbyOverlay()
                        softStandbyActive = false
                    }
                    remoteSleeping = false
                    // Keep Wi-Fi awake while the TV is displaying an app. Some vendor
                    // builds power-save the WLAN interface under video-decoder load.
                    releaseCpuWakeLock()
                }
            }
        }
    }
    @Volatile private var mouseInjectorProcess: Process? = null
    @Volatile private var mouseInjectorWriter: BufferedWriter? = null
    @Volatile private var mouseInjectorResponses: LinkedBlockingQueue<String>? = null
    @Volatile private var lastMouseInjectorError: String = ""
    @Volatile private var adbInputProcess: Process? = null
    @Volatile private var adbInputWriter: BufferedWriter? = null
    @Volatile private var adbInputResponses: LinkedBlockingQueue<String>? = null
    @Volatile private var lastAdbInputError: String = ""
    private val adbInputLock = Any()
    private val mouseInjectorLock = Any()
    @Volatile private var cursorOverlay: RadikCursorOverlay? = null
    @Volatile private var remoteSleeping = false
    @Volatile private var softStandbyActive = false
    @Volatile private var standbyOverlayView: View? = null
    @Volatile private var standbyWindowManager: WindowManager? = null
    @Volatile private var cachedDisplaySize: Pair<Int, Int>? = null
    @Volatile private var cinemaPackage: String = ""
    @Volatile private var cinemaLastSeenAt: Long = 0L
    @Volatile private var lastCommandSequence: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val localCommandExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "radik-local-remote").apply { isDaemon = true }
    }
    private val releaseWakeLocksTask = Runnable { releaseCpuWakeLock() }
    private val serviceWatchdog = object : Runnable {
        override fun run() {
            if (worker?.isAlive != true) startServerIfNeeded()
            when (readWakefulness()) {
                false -> {
                    remoteSleeping = true
                    acquireWifiWakeLock()
                    if (cpuWakeLock?.isHeld != true) acquireCpuWakeLock()
                }
                true -> {
                    acquireWifiWakeLock()
                    if (softStandbyActive) {
                        remoteSleeping = true
                        if (cpuWakeLock?.isHeld != true) acquireCpuWakeLock()
                    } else {
                        remoteSleeping = false
                        releaseCpuWakeLock()
                    }
                }
                null -> { }
            }
            val host = localIpv4()
            if (host != "127.0.0.1" && serverSocket?.isClosed == false) {
                serverUrl = "http://$host:${serverPort()}/?k=$token"
                serverReady = true
            }
            mainHandler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        lastCommandSequence = getSharedPreferences("radik_remote_pairing", MODE_PRIVATE)
            .getLong("last_command_sequence", 0L)
        createNotificationChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        registerDisplayPowerReceiver()
        startServerIfNeeded()
        // Start the persistent root input injector before the first iPhone key press.
        // Warm-up runs off the main thread; button events then only write one short line.
        Thread({
            synchronized(adbInputLock) { ensureAdbInputServerLocked() }
        }, "radik-input-warmup").apply { isDaemon = true; start() }
        // Keep the WLAN interface available while VK Video or another foreground app
        // is using the decoder/network. CPU is held only during standby.
        acquireWifiWakeLock()
        if (readWakefulness() == false) {
            remoteSleeping = true
            acquireCpuWakeLock()
        }
        mainHandler.removeCallbacks(serviceWatchdog)
        mainHandler.postDelayed(serviceWatchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        registerDisplayPowerReceiver()
        startServerIfNeeded()
        if (intent?.action == ACTION_LOCAL_COMMAND) {
            val command = intent.getStringExtra(EXTRA_LOCAL_COMMAND).orEmpty()
            if (command in keyEvents.keys) {
                localCommandExecutor.execute {
                    if (command != "POWER") synchronized(adbInputLock) { ensureAdbInputServerLocked() }
                    val ok = processRemoteCommand(command)
                    android.util.Log.d("РадикRemote", "In-app command=$command ok=$ok")
                }
            }
        }
        acquireWifiWakeLock()
        if (readWakefulness() == false) {
            remoteSleeping = true
            acquireCpuWakeLock()
        }
        mainHandler.removeCallbacks(serviceWatchdog)
        mainHandler.postDelayed(serviceWatchdog, WATCHDOG_INTERVAL_MS)
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Radik Control", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Локальный пульт управления телевизором"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_menu_directions)
            .setContentTitle("Radik Control активен")
            .setContentText("Веб-пульт Chrome доступен в локальной сети")
            .setOngoing(true)
            .build()
    }

    @Synchronized private fun startServerIfNeeded() {
        if (worker?.isAlive == true) return
        try { serverSocket?.close() } catch (_: Exception) { }
        serverReady = false
        worker = Thread({
            try {
                val socket = ServerSocket(serverPort(), 24, java.net.InetAddress.getByName("0.0.0.0"))
                serverSocket = socket
                token = getOrCreateStableToken()
                val host = localIpv4()
                serverUrl = "http://$host:${socket.localPort}/?k=$token"
                serverReady = true
                while (!socket.isClosed) {
                    val client = socket.accept()
                    Thread({ handleClient(client) }, "radik-control-client").apply { isDaemon = true; start() }
                }
            } catch (_: Exception) {
                serverReady = false
                serverUrl = ""
            }
        }, "radik-control-server").apply { isDaemon = true; start() }
    }

    /**
     * Keep the pairing URL stable across service restarts so the iPhone Home Screen
     * shortcut remains usable. The random token is private to this TV installation.
     */
    private fun getOrCreateStableToken(): String {
        val prefs = getSharedPreferences("radik_remote_pairing", MODE_PRIVATE)
        val saved = prefs.getString("access_token", null)
        if (!saved.isNullOrBlank()) return saved
        val generated = ByteArray(24).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        prefs.edit().putString("access_token", generated).commit()
        return generated
    }

    private fun serverPort(): Int = when {
        packageName.endsWith(".assisdev") -> 8766
        packageName == "com.radik.ios.tv" -> 8767
        else -> SERVER_PORT
    }

    private fun localIpv4(): String {
        val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan", true) || it.name.startsWith("wifi", true)) 0 else 1 }
        for (network in interfaces) {
            for (address in Collections.list(network.inetAddresses)) {
                if (address is Inet4Address && !address.isLoopbackAddress && !address.isLinkLocalAddress) {
                    address.hostAddress?.let { return it }
                }
            }
        }
        return "127.0.0.1"
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            // Small remote commands and acknowledgements should not wait for Nagle coalescing.
            client.tcpNoDelay = true
            client.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val request = reader.readLine() ?: return
            val parts = request.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val separator = line.indexOf(':')
                if (separator > 0) headers[line.substring(0, separator).lowercase()] = line.substring(separator + 1).trim()
            }
            val path = target.substringBefore("?")
            val query = target.substringAfter("?", "").split("&").mapNotNull { item ->
                val pair = item.split("=", limit = 2)
                if (pair.size == 2) URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8") else null
            }.toMap()
            if (query["k"] != token) {
                respond(client, 403, "text/plain; charset=utf-8", "Доступ запрещён")
                return
            }
            if (method == "GET" && path == "/health") {
                val healthy = serverSocket?.isClosed == false && worker?.isAlive == true
                val result = JSONObject().put("ok", healthy).put("service", "foreground")
                    .put("assistant", true).put("port", serverPort())
                respond(client, if (healthy) 200 else 503, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/assistant") {
                respond(client, 200, "text/html; charset=utf-8", AssistantWebUi.html(token))
                return
            }
            if (method == "POST" && path == "/assistant/prepare") {
                val payload = readJsonBody(reader, headers, 4096)
                val result = prepareAssistantCommand(payload?.optString("text").orEmpty())
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/assistant/execute") {
                val payload = readJsonBody(reader, headers, 512)
                val result = executeAssistantCommand(payload?.optString("id").orEmpty())
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/state") {
                respond(client, 200, "application/json; charset=utf-8", readRemoteState().toString())
                return
            }
            if (method == "GET" && path == "/terminal/state") {
                val requestedRevision = query["outRev"]?.toLongOrNull() ?: -1L
                val state = RadikRemoteIpc.call(this, "terminalState") 
                val outputRevision = state.getLong("revision")
                val result = JSONObject()
                    .put("active", state.getBoolean("active"))
                    .put("input", state.getString("input").orEmpty())
                    .put("outputRevision", outputRevision)
                if (requestedRevision != outputRevision) result.put("output", state.getString("output").orEmpty())
                respond(client, 200, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/terminal/history/clear") {
                val cleared = RadikRemoteIpc.call(this, "terminalClearHistory").getBoolean("ok")
                respond(client, if (cleared) 200 else 500, "application/json; charset=utf-8",
                    JSONObject().put("ok", cleared)
                        .put("message", if (cleared) "История команд очищена" else "Не удалось очистить историю").toString())
                return
            }
            if (method == "POST" && path == "/terminal/exec") {
                val payload = readJsonBody(reader, headers, 8192)
                val command = payload?.optString("command").orEmpty().trim()
                val root = payload?.optBoolean("root") == true
                val confirmed = payload?.optBoolean("confirmed") == true
                if (command.isBlank() || command.length > 4096) {
                    respond(client, 400, "application/json; charset=utf-8",
                        JSONObject().put("ok", false).put("message", "Пустая или слишком длинная команда").toString())
                    return
                }
                val lower = command.lowercase()
                val risky = listOf("rm ", "rm\\t", "reboot", "shutdown", "poweroff", "dd ", "flash",
                    "erase", "wipe", "format", "mkfs", "mount ", "umount", "setprop", "pm disable",
                    "pm uninstall", "pm clear", "settings put", "svc power", "kill ", "killall",
                    "chmod ", "chown ", "mv ", ">/dev/block", "of=/dev/", "if=/dev/").any { lower.contains(it) }
                if ((root || risky) && !confirmed) {
                    respond(client, 409, "application/json; charset=utf-8",
                        JSONObject().put("ok", false).put("confirmationRequired", true)
                            .put("message", if (root) "ROOT-команда требует подтверждения" else "Команда может изменить систему или данные и требует подтверждения").toString())
                    return
                }
                // The provider runs in the app's main process and starts the executor without UI.
                val started = RadikRemoteIpc.execute(this, command, root)
                respond(client, if (started) 202 else 500, "application/json; charset=utf-8",
                    JSONObject().put("ok", started).put("running", started)
                        .put("message", if (started) "Команда отправлена в фоновый терминал" else "Не удалось запустить команду").toString())
                return
            }
            if (method == "POST" && path == "/keyboard/text") {
                val payload = readJsonBody(reader, headers, 4096)
                val text = payload?.optString("text").orEmpty()
                val finish = payload?.optBoolean("finish") == true
                val ok = if (finish) RadikRemoteIpc.deliver(this, "finish", "")
                    else RadikRemoteIpc.deliver(this, "update", text)
                val result = JSONObject().put("ok", ok).put(
                    "message",
                    if (ok) "Текст передан на ТВ" else "Клавиатура Radik не активна. Проверь выбранную клавиатуру и фокус поля на ТВ."
                )
                respond(client, if (ok) 200 else 409, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/terminal/input") {
                val payload = readJsonBody(reader, headers, 8192)
                val text = payload?.optString("text").orEmpty()
                if (text.length > 4096) {
                    respond(client, 400, "application/json; charset=utf-8", JSONObject().put("ok", false).put("message", "Слишком длинный текст").toString())
                    return
                }
                val active = RadikRemoteIpc.deliver(this, "terminalInput", text, payload?.optBoolean("submit") == true)
                val result = JSONObject().put("ok", true).put("active", active)
                respond(client, 200, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/manifest.webmanifest") {
                val manifest = """{"id":"/?k=$token","name":"Radik Control","short_name":"Radik","start_url":"/?k=$token","scope":"/","display":"standalone","background_color":"#101820","theme_color":"#101820"}"""
                respond(client, 200, "application/manifest+json; charset=utf-8", manifest)
                return
            }
            if (method == "GET" && path == "/files-ui") {
                respond(client, 200, "text/html; charset=utf-8", filesHtml())
                return
            }
            if (method == "GET" && path == "/") {
                respond(client, 200, "text/html; charset=utf-8", remoteHtml())
                return
            }
            if (method == "GET" && path == "/protocol/status") {
                respond(client, 200, "application/json; charset=utf-8", probeAndroidTvRemoteProtocol().toString())
                return
            }
            if (method == "GET" && path == "/apps") {
                respond(client, 200, "application/json; charset=utf-8", listInstalledApps().toString())
                return
            }
            if (method == "POST" && path == "/apps/launch") {
                val payload = readJsonBody(reader, headers, 512)
                val packageName = payload?.optString("package").orEmpty()
                val ok = launchInstalledApp(packageName)
                val result = JSONObject().put("ok", ok).put("message", if (ok) "Приложение запускается" else "Не удалось запустить приложение")
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/apps/favorite") {
                val payload = readJsonBody(reader, headers, 512)
                val appKey = payload?.optString("package").orEmpty()
                val favorite = payload?.optBoolean("favorite") ?: false
                val ok = updateInstalledAppFavorite(appKey, favorite)
                val result = JSONObject().put("ok", ok).put("favorite", favorite)
                    .put("message", if (ok) "Избранное обновлено" else "Не удалось изменить избранное")
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/file") {
                respondRootDownload(client, query["path"] ?: "")
                return
            }
            if (method == "GET" && path == "/files") {
                val requestedPath = query["path"] ?: "/storage/emulated/0"
                val result = listRootDirectory(requestedPath)
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/files/open") {
                val payload = readJsonBody(reader, headers, 8192)
                val result = openFileOnTv(payload?.optString("path").orEmpty())
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/files/install") {
                val payload = readJsonBody(reader, headers, 8192)
                val candidatePath = payload?.optString("path").orEmpty()
                val latch = CountDownLatch(1)
                val installResult = arrayOf("Не удалось запустить установщик.")
                ApkTransferManager.requestInstallFile(this, java.io.File(candidatePath)) { message ->
                    installResult[0] = message
                    latch.countDown()
                }
                val completed = try { latch.await(45, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                val result = JSONObject()
                    .put("ok", completed)
                    .put("message", if (completed) installResult[0] else "Подготовка APK заняла слишком много времени. Проверь телевизор.")
                respond(client, if (completed) 200 else 504, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path.startsWith("/files/")) {
                val payload = readJsonBody(reader, headers, 400_000)
                val result = when (path) {
                    "/files/folder" -> RadikWebFileManager.createFolder(payload?.optString("parent").orEmpty(), payload?.optString("name").orEmpty())
                    "/files/rename" -> RadikWebFileManager.rename(payload?.optString("path").orEmpty(), payload?.optString("name").orEmpty())
                    "/files/move" -> RadikWebFileManager.move(payload?.optString("path").orEmpty(), payload?.optString("destination").orEmpty())
                    "/files/copy" -> RadikWebFileManager.copy(payload?.optString("path").orEmpty(), payload?.optString("destination").orEmpty())
                    "/files/delete" -> RadikWebFileManager.deletePermanently(payload?.optString("path").orEmpty())
                    "/files/upload/start" -> RadikWebFileManager.beginUpload(payload?.optString("parent").orEmpty(), payload?.optString("name").orEmpty(), payload?.optLong("size", -1L) ?: -1L)
                    "/files/upload/chunk" -> RadikWebFileManager.appendUploadChunk(payload?.optString("uploadId").orEmpty(), payload?.optString("data").orEmpty())
                    "/files/upload/finish" -> RadikWebFileManager.finishUpload(payload?.optString("uploadId").orEmpty())
                    "/files/upload/cancel" -> { RadikWebFileManager.cancelUpload(payload?.optString("uploadId").orEmpty()); JSONObject().put("ok", true) }
                    else -> JSONObject().put("ok", false).put("message", "Неизвестная операция")
                }
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/tap") {
                val length = (headers["content-length"] ?: "0").toIntOrNull() ?: 0
                if (length !in 2..256) {
                    respond(client, 400, "application/json; charset=utf-8", """{"ok":false}""")
                    return
                }
                val body = readHttpBody(reader, length, 8192)
                val payload = try { JSONObject(body ?: "") } catch (_: Exception) { JSONObject() }
                val x = payload.optInt("x", -1)
                val y = payload.optInt("y", -1)
                val ok = executeScreenTap(x, y)
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", """{"ok":$ok}""")
                return
            }
            if (method == "POST" && path == "/pointer") {
                val length = (headers["content-length"] ?: "0").toIntOrNull() ?: 0
                if (length !in 2..256) {
                    respond(client, 400, "application/json; charset=utf-8", """{"ok":false}""")
                    return
                }
                val body = readHttpBody(reader, length, 8192)
                val payload = try { JSONObject(body ?: "") } catch (_: Exception) { JSONObject() }
                val action = payload.optString("action")
                val x = payload.optInt("x", -1)
                val y = payload.optInt("y", -1)
                val ok = executeMouseEvent(action, x, y)
                val result = JSONObject().put("ok", ok)
                if (!ok) result.put("error", lastMouseInjectorError.ifBlank { "INJECTION_FAILED" })
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/apk/download") {
                val contentType = headers["content-type"] ?: ""
                val length = (headers["content-length"] ?: "-1").toIntOrNull() ?: -1
                if (!contentType.startsWith("application/json", true) || length !in 2..8192) {
                    respond(client, 400, "application/json; charset=utf-8", """{"ok":false,"message":"Некорректный запрос"}""")
                    return
                }
                val body = readHttpBody(reader, length, 8192)
                val payload = try { JSONObject(body ?: "") } catch (_: Exception) { JSONObject() }
                val result = ApkTransferManager.download(this, payload.optString("url"), payload.optString("sha256"))
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/apk/install") {
                val message = ApkTransferManager.requestInstall(this)
                respond(client, 200, "application/json; charset=utf-8", JSONObject().put("ok", true).put("message", message).toString())
                return
            }
            if (method == "POST" && path == "/cmd") {
                val length = (headers["content-length"] ?: "0").toIntOrNull()?.coerceIn(0, 4096) ?: 0
                val body = readHttpBody(reader, length, 8192)
                val payload = try { JSONObject(body ?: "") } catch (_: Exception) { JSONObject() }
                val command = payload.optString("command")
                val commandStartedAt = System.nanoTime()
                val ok = processRemoteCommand(command)
                val commandElapsedMs = (System.nanoTime() - commandStartedAt) / 1_000_000L
                val result = JSONObject().put("ok", ok).put("sleeping", remoteSleeping)
                    .put("serverMs", commandElapsedMs)
                respond(client, if (ok) 200 else 400, "application/json", result.toString())
                return
            }
            respond(client, 404, "text/plain", "Not found")
        }
    }

    @Synchronized
    private fun processRemoteCommand(command: String): Boolean {
        if (command != "POWER" && (remoteSleeping || softStandbyActive)) return false
        val text = if (command.startsWith("TEXT:")) command.removePrefix("TEXT:") else null
        return when {
            text != null -> executeText(text)
            else -> keyEvents[command]?.let { executeKey(it) } ?: false
        }
    }

    /**
     * Read the foreground app and its MediaSession state. Automatic cinema switching is
     * intentionally conservative: it requires a playing session belonging to the foreground app.
     */
    private fun readRemoteState(): JSONObject {
        val foregroundDump = runRootOutput("dumpsys activity activities") ?: ""
        val mediaDump = runRootOutput("dumpsys media_session") ?: ""
        val foregroundPackage = Regex("(?:mResumedActivity|topResumedActivity).*?\\s([A-Za-z0-9_.]+)/(?:[A-Za-z0-9_.$]+)")
            .find(foregroundDump)?.groupValues?.getOrNull(1).orEmpty()
        val sessionBlocks = mediaDump.split("MediaSessionRecord")
        val foregroundSession = sessionBlocks.firstOrNull { it.contains(foregroundPackage) && foregroundPackage.isNotBlank() }.orEmpty()
        val playbackState = Regex("state=(\\d+)").find(foregroundSession)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val playing = playbackState == 3 || playbackState == 6
        val paused = playbackState == 2
        val videoApp = isLikelyVideoPackage(foregroundPackage)
        val now = System.currentTimeMillis()
        val autoCinema = when {
            playing && videoApp -> {
                cinemaPackage = foregroundPackage
                cinemaLastSeenAt = now
                true
            }
            paused && videoApp && cinemaPackage == foregroundPackage -> {
                cinemaLastSeenAt = now
                true
            }
            foregroundPackage == cinemaPackage && cinemaPackage.isNotBlank() &&
                playbackState == null && now - cinemaLastSeenAt < 12_000L -> true
            else -> {
                if (foregroundPackage != cinemaPackage || playbackState == 0 || playbackState == 1 ||
                    now - cinemaLastSeenAt >= 12_000L) {
                    cinemaPackage = ""
                    cinemaLastSeenAt = 0L
                }
                false
            }
        }
        val size = cachedDisplaySize ?: synchronized(this) {
            cachedDisplaySize ?: run {
                val sizeOutput = runRootOutput("wm size") ?: ""
                val sizeMatch = Regex("Override size: (\\d+)x(\\d+)").find(sizeOutput)
                    ?: Regex("Physical size: (\\d+)x(\\d+)").find(sizeOutput)
                Pair(
                    sizeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1920,
                    sizeMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 1080
                ).also { cachedDisplaySize = it }
            }
        }
        val width = size.first
        val height = size.second
        return JSONObject()
            .put("ok", true)
            .put("foregroundPackage", foregroundPackage)
            .put("playbackState", playbackState ?: -1)
            .put("playing", playing)
            .put("likelyVideoApp", videoApp)
            .put("autoCinema", autoCinema)
            .put("width", width)
            .put("height", height)
    }

    private fun isLikelyVideoPackage(packageName: String): Boolean {
        val value = packageName.lowercase()
        return listOf(
            "youtube", "netflix", "ivi", "kinopoisk", "wink", "okko", "rutube",
            "vkvideo", "megogo", "plex", "videolan", "vlc", "mxtech",
            "chrome", "browser", "firefox", "opera", "yandex"
        ).any { value.contains(it) }
    }

    private fun runRootOutput(command: String): String? {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText().take(512_000) }
            if (!process.waitFor(2500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() == 0) output else null
        } catch (_: Exception) { null }
    }

    /**
     * Send events through Radiq's private root-side SOURCE_MOUSE injector.
     * This does not alter or disable the television's stock remote pointer.
     */
    private fun executeMouseEvent(action: String, x: Int, y: Int): Boolean {
        if (x !in 0..16384 || y !in 0..16384 || !refreshRemotePowerState()) return false
        if (action == "menu") return executeKey("82")
        val command = when (action) {
            "move" -> "MOVE $x $y"
            "down" -> "DOWN $x $y"
            "up" -> "UP $x $y"
            "click" -> "CLICK $x $y"
            "scrollUp" -> "SCROLL $x $y V 1"
            "scrollDown" -> "SCROLL $x $y V -1"
            "scrollLeft" -> "SCROLL $x $y H -1"
            "scrollRight" -> "SCROLL $x $y H 1"
            else -> return false
        }
        // Show and move the visible pointer independently of injection acceptance:
        // some vendor TV builds accept neither hover rendering nor cursor decoration,
        // while the touchpad position itself must remain visible to the user.
        mainHandler.post {
            try {
                val cursor = cursorOverlay ?: RadikCursorOverlay(this).also { cursorOverlay = it }
                cursor.showAt(x, y)
                if (action == "click") cursor.clickPulse()
            } catch (error: Exception) {
                android.util.Log.w("RadikCursor", "Pointer unavailable: ${error.message}")
            }
        }
        return sendMouseInjectorCommand(command)
    }

    private fun sendMouseInjectorCommand(command: String): Boolean = synchronized(mouseInjectorLock) {
        if (!ensureMouseInjectorLocked()) {
            if (lastMouseInjectorError.isBlank()) lastMouseInjectorError = "INJECTOR_START_FAILED"
            return@synchronized false
        }
        val writer = mouseInjectorWriter ?: return@synchronized false
        val responses = mouseInjectorResponses ?: return@synchronized false
        try {
            writer.write(command)
            writer.newLine()
            writer.flush()
            val deadline = System.currentTimeMillis() + 100L
            while (System.currentTimeMillis() < deadline) {
                val line = responses.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (line == "RADIQ_OK") {
                    lastMouseInjectorError = ""
                    return@synchronized true
                }
                if (line.startsWith("RADIQ_ERR:")) {
                    lastMouseInjectorError = line.removePrefix("RADIQ_ERR:").take(180)
                    stopMouseInjectorLocked()
                    return@synchronized false
                }
                // Ignore harmless app_process diagnostics; wait for the protocol reply.
            }
            lastMouseInjectorError = "INJECTOR_TIMEOUT"
            stopMouseInjectorLocked()
            false
        } catch (error: Exception) {
            lastMouseInjectorError = "INJECTOR_IO:" + (error.message ?: error.javaClass.simpleName).take(140)
            stopMouseInjectorLocked()
            false
        }
    }

    private fun ensureMouseInjectorLocked(): Boolean {
        val existing = mouseInjectorProcess
        if (existing?.isAlive == true && mouseInjectorWriter != null && mouseInjectorResponses != null) {
            return true
        }
        stopMouseInjectorLocked()
        return try {
            val apkPath = applicationInfo.sourceDir
            val safeApkPath = apkPath.replace("'", "'\\''")
            val command = "CLASSPATH='$safeApkPath' /system/bin/app_process /system/bin com.lighttv.launcher.RootMouseInjector"
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val responses = LinkedBlockingQueue<String>()
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        responses.offer(line)
                    }
                } catch (_: Exception) { }
            }, "radik-mouse-injector-reader").apply {
                isDaemon = true
                start()
            }
            mouseInjectorProcess = process
            mouseInjectorWriter = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            mouseInjectorResponses = responses
            val deadline = System.currentTimeMillis() + 3500L
            while (System.currentTimeMillis() < deadline) {
                val line = responses.poll(250, TimeUnit.MILLISECONDS) ?: continue
                if (line == "RADIQ_READY") {
                    lastMouseInjectorError = ""
                    return true
                }
                if (line.startsWith("RADIQ_ERR:")) {
                    // Preserve the actual root-side startup failure instead of hiding it
                    // behind the generic INJECTOR_NOT_READY status.
                    lastMouseInjectorError = line.removePrefix("RADIQ_ERR:").take(180)
                    stopMouseInjectorLocked()
                    return false
                }
            }
            val exitCode = if (!process.isAlive) {
                try { process.exitValue().toString() } catch (_: Exception) { "unknown" }
            } else null
            lastMouseInjectorError = if (exitCode != null) {
                "INJECTOR_PROCESS_EXIT:$exitCode"
            } else {
                "INJECTOR_NO_READY_TIMEOUT"
            }
            stopMouseInjectorLocked()
            false
        } catch (error: Exception) {
            lastMouseInjectorError = "INJECTOR_START:" + (error.message ?: error.javaClass.simpleName).take(140)
            stopMouseInjectorLocked()
            false
        }
    }

    private fun stopMouseInjectorLocked() {
        try {
            mouseInjectorWriter?.apply {
                write("QUIT")
                newLine()
                flush()
            }
        } catch (_: Exception) { }
        try { mouseInjectorProcess?.waitFor(300, TimeUnit.MILLISECONDS) } catch (_: Exception) { }
        try { mouseInjectorProcess?.destroy() } catch (_: Exception) { }
        mouseInjectorWriter = null
        mouseInjectorResponses = null
        mouseInjectorProcess = null
    }

    /** Inject a real touch at the source screenshot coordinates, using the TV's root shell. */
    @Synchronized
    private fun executeScreenTap(x: Int, y: Int): Boolean {
        if (x !in 0..16384 || y !in 0..16384 || !refreshRemotePowerState()) return false
        val command = "P 0 $x $y"
        val down = sendAdbInputCommand(command)
        val up = sendAdbInputCommand("P 1 $x $y")
        return (down && up) || runInputCommand(listOf("tap", x.toString(), y.toString()))
    }

    private fun executeKey(key: String): Boolean {
        if (key == "POWER") return executePowerToggle()
        // Prefer the persistent low-latency injector; fall back to Android's
        // standard input command if the vendor rejects an injected event.
        if (sendAdbInputCommand("K $key 0 0")) return true
        android.util.Log.w("РадикRemote", "Persistent input failed ($lastAdbInputError); trying input keyevent $key")
        return runInputCommand(listOf("keyevent", key))
    }

    /**
     * Explicit sleep latch prevents commands from being executed after the display turns off.
     * The latch is cleared only after Android reports the TV interactive again.
     */
    private fun refreshRemotePowerState(): Boolean {
        if (softStandbyActive) {
            remoteSleeping = true
            return false
        }
        return when (readWakefulness()) {
            true -> {
                if (remoteSleeping) {
                    remoteSleeping = false
                }
                true
            }
            false -> {
                remoteSleeping = true
                false
            }
            null -> false
        }
    }

    private fun executePowerToggle(): Boolean {
        // Soft standby is a black overlay, not Android/vendor suspend. The display stays
        // logically awake so Wi-Fi and this HTTP service remain reachable from Safari.
        if (softStandbyActive) {
            val restored = hideSoftStandbyOverlay()
            if (restored) {
                softStandbyActive = false
                remoteSleeping = false
        releaseCpuWakeLock()
            }
            return restored
        }

        // If the TV was put into real standby by its physical remote, try the dedicated
        // wake key. Never send KEYCODE_POWER because it is a toggle.
        if (remoteSleeping || readWakefulness() == false) {
            if (cpuWakeLock?.isHeld != true || wifiWakeLock?.isHeld != true) acquireRemoteWakeLocks()
            val woke = wakeTelevision()
            if (woke) {
                softStandbyActive = false
                remoteSleeping = false
                hideSoftStandbyOverlay()
        releaseCpuWakeLock()
            } else {
                remoteSleeping = true
            }
            return woke
        }

        if (readWakefulness() != true) return false

        mainHandler.removeCallbacks(releaseWakeLocksTask)
        acquireRemoteWakeLocks()
        val blanked = showSoftStandbyOverlay()
        if (!blanked) {
            remoteSleeping = false
        releaseCpuWakeLock()
            return false
        }
        softStandbyActive = true
        remoteSleeping = true
        return true
    }

    /**
     * Draw a non-touchable black application overlay and dim its window to zero.
     * FLAG_KEEP_SCREEN_ON prevents the vendor from entering deep standby; no system
     * SLEEP key is sent, so the Safari control service and Wi-Fi stay alive.
     */
    private fun runOnMainBlocking(action: () -> Boolean): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) return action()
        val result = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        mainHandler.post {
            try { result.set(action()) } catch (_: Exception) { result.set(false) }
            finally { latch.countDown() }
        }
        return try { latch.await(3, TimeUnit.SECONDS) && result.get() } catch (_: InterruptedException) { false }
    }

    private fun showSoftStandbyOverlay(): Boolean {
        if (standbyOverlayView != null) return true
        val appOps = runRootOutput("appops set $packageName SYSTEM_ALERT_WINDOW allow")
        if (appOps == null || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this))) {
            return false
        }
        return runOnMainBlocking {
            if (standbyOverlayView != null) {
                true
            } else {
                val manager = getSystemService(WINDOW_SERVICE) as WindowManager
                val overlay = FrameLayout(this).apply {
                    setBackgroundColor(Color.BLACK)
                    isFocusable = false
                    isFocusableInTouchMode = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.OPAQUE
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    screenBrightness = 0.0f
                    title = "Radik Soft Standby"
                }
                manager.addView(overlay, params)
                standbyWindowManager = manager
                standbyOverlayView = overlay
                true
            }
        }
    }

    private fun hideSoftStandbyOverlay(): Boolean {
        val existing = standbyOverlayView ?: return true
        return runOnMainBlocking {
            val current = standbyOverlayView ?: return@runOnMainBlocking true
            standbyWindowManager?.removeViewImmediate(current)
            standbyOverlayView = null
            standbyWindowManager = null
            true
        }
    }

    /** Wake only through Android's dedicated wake key; do not use the POWER toggle. */
    private fun wakeTelevision(): Boolean {
        runInputCommand(listOf("keyevent", "224")) // KEYCODE_WAKEUP
        return waitUntilInteractive(5_000L)
    }

    private fun waitUntilNonInteractive(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (readWakefulness() == false) return true
            try { Thread.sleep(100L) } catch (_: InterruptedException) { return false }
        }
        return readWakefulness() == false
    }

    private fun registerDisplayPowerReceiver() {
        if (displayPowerReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(displayPowerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(displayPowerReceiver, filter)
        }
        displayPowerReceiverRegistered = true
    }

    private fun waitUntilInteractive(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (readWakefulness() == true) return true
            try { Thread.sleep(100L) } catch (_: InterruptedException) { return false }
        }
        return readWakefulness() == true
    }

    /** true = interactive display, false = screen off/dozing, null = state unavailable. */
    private fun readWakefulness(): Boolean? {
        return try {
            getSystemService(PowerManager::class.java).isInteractive
        } catch (_: Exception) {
            null
        }
    }

    private fun acquireCpuWakeLock() {
        try {
            val powerManager = getSystemService(PowerManager::class.java)
            if (cpuWakeLock?.isHeld != true) {
                cpuWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "RadikControl:Cpu"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) { }
    }

    /**
     * Keep Wi-Fi enabled for the lifetime of the remote service. On this class of TV,
     * launching a demanding video app can trigger vendor WLAN power-save even though
     * the display remains on; a short Safari command then looks like a lost pairing.
     */
    private fun acquireWifiWakeLock() {
        try {
            val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
            if (wifiWakeLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                wifiWakeLock = wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL,
                    "RadikControl:Wifi"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) { }
    }

    private fun acquireRemoteWakeLocks() {
        acquireCpuWakeLock()
        acquireWifiWakeLock()
    }

    // Display wake/sleep transitions release only the CPU lock. Wi-Fi stays available
    // until the service is destroyed, so Safari does not lose the TV's LAN endpoint.
    private fun releaseCpuWakeLock() {
        try {
            cpuWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) { }
        cpuWakeLock = null
    }

    private fun releaseRemoteWakeLocks() {
        releaseCpuWakeLock()
        try {
            wifiWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) { }
        wifiWakeLock = null
    }



    /**
     * myRemote speaks Android TV Remote Protocol over mutually-authenticated TLS.
     * Probe the TV's own protocol listener before attempting pairing; an open port
     * is only a compatibility signal, not proof that a client certificate is paired.
     */
    private fun probeAndroidTvRemoteProtocol(): JSONObject {
        fun reachable(port: Int): Boolean = try {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", port), 350)
                true
            }
        } catch (_: Exception) { false }
        val session = reachable(6466)
        val pairing = reachable(6467)
        return JSONObject().put("ok", true).put("sessionPort", session).put("pairingPort", pairing)
            .put("paired", false)
            .put("message", when {
                session -> "Порт Android TV Remote доступен; TLS-пара и сертификат ещё не настроены"
                pairing -> "Доступен только порт pairing; нужна проверка TLS-подключения"
                else -> "Android TV Remote Protocol не обнаружен; управление работает через root/ADB"
            })
    }


    /**
     * HTTP Content-Length counts UTF-8 bytes, while BufferedReader counts UTF-16 chars.
     * Count encoded bytes per Unicode code point so Cyrillic/emoji text does not block
     * the request waiting for bytes that have already been decoded into fewer chars.
     */
    private fun readHttpBody(reader: BufferedReader, length: Int, maxLength: Int): String? {
        if (length !in 0..maxLength) return null
        val body = StringBuilder()
        var bytesRead = 0
        var pendingHighSurrogate: Char? = null
        while (bytesRead < length) {
            val value = reader.read()
            if (value < 0) return null
            val ch = value.toChar()
            val pending = pendingHighSurrogate
            if (pending != null) {
                if (Character.isLowSurrogate(ch)) {
                    body.append(pending).append(ch)
                    bytesRead += 4
                    pendingHighSurrogate = null
                    continue
                } else {
                    body.append(pending)
                    bytesRead += 3
                    pendingHighSurrogate = null
                }
            }
            if (Character.isHighSurrogate(ch)) {
                pendingHighSurrogate = ch
            } else {
                body.append(ch)
                bytesRead += when {
                    ch.code <= 0x7f -> 1
                    ch.code <= 0x7ff -> 2
                    else -> 3
                }
            }
        }
        pendingHighSurrogate?.let { body.append(it) }
        return body.toString()
    }

    private fun prepareAssistantCommand(rawText: String): JSONObject {
        if (rawText.isBlank() || rawText.length > 240) {
            return JSONObject().put("ok", false).put("message", "Напиши короткую команду или запрос (до 240 символов).")
        }
        val parsed = assistantParser.parse(rawText)
        if (parsed is com.radik.assistant.ParseResult.NotRecognized) {
            val message = "Пока не распознала запрос. Я умею управлять телевизором и открывать поиск. Попробуй: «Открой YouTube» или «Найди погоду в Краснодаре»."
            speakAssistantResponse(message)
            return JSONObject().put("ok", false).put("message", message)
        }
        if (parsed is com.radik.assistant.ParseResult.NeedsClarification) {
            speakAssistantResponse(parsed.prompt)
            return JSONObject().put("ok", false).put("message", parsed.prompt)
        }
        val intent = (parsed as com.radik.assistant.ParseResult.Matched).intent
        var resolvedPackage: String? = null
        var resolvedLabel: String? = null
        if (intent is AssistantIntent.LaunchApp) {
            val apps = listInstalledApps().optJSONArray("apps") ?: org.json.JSONArray()
            val wanted = normalizeAssistantAppName(intent.spokenName)
            val matches = mutableListOf<Pair<String, String>>()
            for (index in 0 until apps.length()) {
                val app = apps.optJSONObject(index) ?: continue
                val label = app.optString("label")
                val packageName = app.optString("package")
                if (normalizeAssistantAppName(label) == wanted ||
                    normalizeAssistantAppName(packageName.substringAfterLast('.')) == wanted) {
                    matches.add(packageName to label)
                }
            }
            if (matches.size != 1) {
                val suggestions = (0 until apps.length()).mapNotNull { apps.optJSONObject(it)?.optString("label") }
                    .filter { normalizeAssistantAppName(it).contains(wanted) || wanted.contains(normalizeAssistantAppName(it)) }
                    .take(5)
                val message = if (suggestions.isEmpty()) "Не нашла установленное приложение «" + intent.spokenName +
                    "». Проверь название или установи его на телевизор."
                else "Уточни приложение: " + suggestions.joinToString(", ") + "."
                speakAssistantResponse(message)
                return JSONObject().put("ok", false).put("message", message)
            }
            resolvedPackage = matches[0].first
            resolvedLabel = matches[0].second
        }

        val id = ByteArray(16).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val now = System.currentTimeMillis()
        pendingAssistantCommands.entries.removeIf { it.value.expiresAt < now }
        pendingAssistantCommands[id] = PendingAssistantCommand(intent, resolvedPackage, now + 60_000L)

        val title: String
        val details: String
        when (intent) {
            is AssistantIntent.LaunchApp -> {
                title = "Открыть " + (resolvedLabel ?: intent.spokenName)
                details = "На телевизоре будет запущено установленное приложение. Ничего не устанавливается и не удаляется."
            }
            is AssistantIntent.KeyCommand -> {
                title = when (intent.command) {
                    "HOME" -> "Перейти на главный экран"
                    "BACK" -> "Вернуться назад"
                    "PAUSE" -> "Поставить воспроизведение на паузу"
                    "PLAY" -> "Продолжить воспроизведение"
                    "NEXT" -> "Перейти к следующему треку или видео"
                    "PREVIOUS" -> "Вернуться к предыдущему треку или видео"
                    "VOL_UP" -> "Увеличить громкость"
                    "VOL_DOWN" -> "Уменьшить громкость"
                    "POWER" -> "Переключить телевизор: сон или пробуждение"
                    else -> "Выполнить команду телевизора"
                }
                details = if (intent.command == "POWER")
                    "Команда переключает режим сна/пробуждения. Возможность пробуждения зависит от прошивки телевизора."
                else "Команда будет отправлена на телевизор."
            }
            is AssistantIntent.SetVolume -> {
                title = "Установить громкость: " + intent.percent + "%"
                details = "Изменится громкость медиапотока Android."
            }
            is AssistantIntent.SetMute -> {
                title = if (intent.muted) "Выключить звук" else "Включить звук"
                details = "Изменится режим отключения звука медиапотока Android."
            }
            is AssistantIntent.SeekRelative -> {
                title = "Перемотка " + (if (intent.direction == AssistantIntent.Direction.BACKWARD) "назад" else "вперёд") +
                    " на " + intent.amount + " " + (if (intent.unit == AssistantIntent.TimeUnit.MINUTES) "мин." else "сек.")
                details = "Плеер получит один стандартный шаг перемотки. Точное число секунд зависит от приложения и не гарантируется."
            }
            is AssistantIntent.WebSearch -> {
                title = "Найти в интернете: " + intent.query
                details = "После подтверждения откроются результаты поиска в Safari на iPhone. Телевизор не будет менять настройки."
            }
        }
        // Only a power/sleep toggle remains gated; routine understood commands run immediately.
        if (intent is AssistantIntent.KeyCommand && intent.command == "POWER") {
            return JSONObject().put("ok", true).put("id", id).put("title", title)
                .put("details", details).put("requiresConfirmation", true)
        }
        return executeAssistantCommand(id)
            .put("executed", true)
            .put("title", title)
            .put("details", details)
    }

    private fun executeAssistantCommand(id: String): JSONObject {
        if (id.length !in 24..40) return JSONObject().put("ok", false).put("message", "Команда недействительна.")
        val pending = pendingAssistantCommands.remove(id)
            ?: return JSONObject().put("ok", false).put("message", "Время подтверждения истекло. Отправь команду ещё раз.")
        if (pending.expiresAt < System.currentTimeMillis()) {
            return JSONObject().put("ok", false).put("message", "Время подтверждения истекло. Отправь команду ещё раз.")
        }
        val intent = pending.intent
        if (intent is AssistantIntent.WebSearch) {
            val url = "https://www.google.com/search?q=" + URLEncoder.encode(intent.query, "UTF-8")
            val message = "Открыла поиск в интернете на iPhone."
            speakAssistantResponse(message)
            return JSONObject().put("ok", true).put("message", message).put("searchUrl", url)
        }
        if (intent !is AssistantIntent.KeyCommand || intent.command != "POWER") {
            if (!refreshRemotePowerState()) {
                return JSONObject().put("ok", false).put("message", "Телевизор спит или его состояние неизвестно. Сначала разбуди его.")
            }
        }
        val ok: Boolean
        val message: String
        when (intent) {
            is AssistantIntent.LaunchApp -> {
                ok = pending.resolvedPackage?.let { launchInstalledApp(it) } == true
                message = if (ok) "Запускаю " + intent.spokenName + "." else "Не удалось запустить приложение."
            }
            is AssistantIntent.KeyCommand -> {
                ok = if (intent.command == "POWER") executePowerToggle()
                    else keyEvents[intent.command]?.let { executeKey(it) } ?: false
                message = if (ok) "Команда отправлена телевизору." else "Телевизор не подтвердил выполнение команды."
            }
            is AssistantIntent.SetVolume -> {
                ok = setMediaVolumePercent(intent.percent)
                message = if (ok) "Громкость установлена на " + intent.percent + "%." else "Не удалось изменить громкость."
            }
            is AssistantIntent.SetMute -> {
                ok = setMediaMuted(intent.muted)
                message = if (ok) { if (intent.muted) "Звук выключен." else "Звук включён." }
                    else "Не удалось изменить звук."
            }
            is AssistantIntent.SeekRelative -> {
                val key = if (intent.direction == AssistantIntent.Direction.BACKWARD) keyEvents["SEEK_BACK"] else keyEvents["SEEK_FORWARD"]
                ok = key?.let { executeKey(it) } == true
                message = if (ok) "Отправлен один шаг перемотки. Его длительность задаёт сам видеоплеер."
                    else "Плеер не принял команду перемотки."
            }
            is AssistantIntent.WebSearch -> {
                ok = false
                message = "Не удалось подготовить поиск."
            }
        }
        speakAssistantResponse(message)
        return JSONObject().put("ok", ok).put("message", message)
    }


    /** Initialize Russian text-to-speech in the persistent TV service, not in the launcher Activity. */
    @Synchronized private fun initializeAssistantSpeech() {
        if (assistantTts != null || assistantTtsInitializing) return
        assistantTtsInitializing = true
        try {
            assistantTts = TextToSpeech(applicationContext) { status ->
                assistantTtsInitializing = false
                if (status == TextToSpeech.SUCCESS) {
                    val tts = assistantTts
                    val result = tts?.setLanguage(Locale("ru", "RU"))
                    assistantTtsReady = result != null &&
                        result != TextToSpeech.LANG_MISSING_DATA &&
                        result != TextToSpeech.LANG_NOT_SUPPORTED
                    if (assistantTtsReady && tts != null) {
                        // Prefer a Russian voice explicitly marked male by the installed TTS engine.
                        // Android does not expose a universal gender flag, so use voice metadata/name when available.
                        val russianVoices = tts.voices.orEmpty().filter { it.locale.language == "ru" }
                        val maleVoice = russianVoices.firstOrNull { voice ->
                            val metadata = (voice.name + " " + voice.features.orEmpty().joinToString(" "))
                                .lowercase(Locale.ROOT)
                            listOf("male", "masculine", "man", "муж").any { marker -> metadata.contains(marker) }
                        }
                        if (maleVoice != null) tts.voice = maleVoice
                        // A slightly lower pitch and lively but clear pace give a warmer masculine delivery.
                        tts.setPitch(0.88f)
                        tts.setSpeechRate(1.04f)
                        pendingAssistantSpeech?.let { speakAssistantResponse(it) }
                    }
                }
            }
        } catch (_: Exception) {
            assistantTtsInitializing = false
            assistantTtsReady = false
        }
    }

    /** Speak concise assistant replies through the TV's active audio output. */
    private fun speakAssistantResponse(rawText: String) {
        val text = rawText.replace(Regex("https?://\\S+"), "").trim().take(700)
        if (text.isBlank()) return
        pendingAssistantSpeech = text
        if (!assistantTtsReady) {
            mainHandler.post { initializeAssistantSpeech() }
            return
        }
        mainHandler.post {
            if (assistantTtsReady) {
                try {
                    assistantTts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "assis-" + System.currentTimeMillis())
                    pendingAssistantSpeech = null
                } catch (_: Exception) { }
            }
        }
    }

    private fun normalizeAssistantAppName(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun setMediaVolumePercent(percent: Int): Boolean {
        if (percent !in 0..100) return false
        return try {
            val audio = getSystemService(AudioManager::class.java) ?: return false
            val maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            if (maximum <= 0) return false
            val target = (maximum * percent / 100f + 0.5f).toInt().coerceIn(0, maximum)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun setMediaMuted(muted: Boolean): Boolean {
        return try {
            val audio = getSystemService(AudioManager::class.java) ?: return false
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE,
                0
            )
            true
        } catch (_: Exception) {
            false
        }
    }


    private fun readJsonBody(reader: BufferedReader, headers: Map<String, String>, maxLength: Int): JSONObject? {
        val length = (headers["content-length"] ?: "0").toIntOrNull() ?: return null
        if (length !in 2..maxLength) return null
        val body = readHttpBody(reader, length, maxLength) ?: return null
        return try { JSONObject(body) } catch (_: Exception) { null }
    }

    /** Package inventory and launch operations exposed to the paired Safari client. */
    @Suppress("DEPRECATION")
    private fun listInstalledApps(): JSONObject {
        val entries = org.json.JSONArray()
        return try {
            // Mirror the launchable app index used by the TV home screen. Hidden apps
            // stay hidden on the iPhone remote too; favorites come from the same prefs.
            val prefs = getSharedPreferences("radik_launcher", MODE_PRIVATE)
            val intents = listOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            )
            val found = linkedMapOf<String, JSONObject>()
            intents.forEach { query ->
                packageManager.queryIntentActivities(query, android.content.pm.PackageManager.MATCH_ALL)
                    .forEach activityLoop@ { info ->
                        val activity = info.activityInfo
                        val pkg = activity.packageName
                        if (pkg == packageName || !activity.enabled || !activity.exported ||
                            !activity.applicationInfo.enabled || prefs.getBoolean("hidden_$pkg", false)) return@activityLoop
                        if (!found.containsKey(pkg)) {
                            val label = info.loadLabel(packageManager)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                            val system = (activity.applicationInfo.flags and
                                (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                                 android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                            found[pkg] = JSONObject().put("label", label).put("package", pkg)
                                .put("system", system).put("enabled", true).put("launchable", true)
                                .put("favorite", prefs.getBoolean("fav_$pkg", false))
                        }
                    }
            }
            found.values.sortedBy { it.optString("label").lowercase() }.forEach { entries.put(it) }
            JSONObject().put("ok", true).put("apps", entries)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("message", error.message ?: "Не удалось получить список приложений")
                .put("apps", entries)
        }
    }

    private fun updateInstalledAppFavorite(appKey: String, favorite: Boolean): Boolean {
        val prefs = getSharedPreferences("radik_launcher", MODE_PRIVATE)
        val key = when {
            appKey.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+")) -> {
                try { packageManager.getApplicationInfo(appKey, 0) } catch (_: Exception) { return false }
                appKey
            }
            else -> return false
        }
        return try { prefs.edit().putBoolean("fav_$key", favorite).commit() } catch (_: Exception) { false }
    }

    private fun launchInstalledApp(packageName: String): Boolean {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return false
        return try {
            val intent = packageManager.getLeanbackLaunchIntentForPackage(packageName)
                ?: packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (_: Exception) { false }
    }

    /**
     * Root-backed read-only directory listing. The browser never supplies shell fragments:
     * paths are absolute, bounded, and reject traversal/control characters before quoting.
     * Names are base64-encoded by the shell so spaces and Unicode survive the wire format.
     */

    /**
     * Stream downloads directly from the root process to Safari. Only a small fixed
     * buffer is held in memory, so large files do not create multi-megabyte byte arrays.
     */
    private fun respondRootDownload(socket: Socket, rawPath: String) {
        if (rawPath.length !in 2..512 || !rawPath.startsWith("/") ||
            rawPath.any { it == '\u0000' || it == '\n' || it == '\r' || it == '\t' } ||
            rawPath.split("/").any { it == ".." }) {
            respond(socket, 400, "application/json; charset=utf-8", JSONObject().put("ok", false).put("message", "Недопустимый путь").toString())
            return
        }
        val safePath = rawPath.replace("'", "'\\''")
        val size = runRootOutput("p='$safePath'; [ -f \"\$p\" ] || exit 3; stat -c '%s' \"\$p\" 2>/dev/null")?.trim()?.toLongOrNull()
        if (size == null || size < 0L || size > 536_870_912L) {
            respond(socket, 400, "application/json; charset=utf-8",
                JSONObject().put("ok", false).put("message", "Файл недоступен или превышает лимит 512 МБ").toString())
            return
        }
        val filename = rawPath.substringAfterLast('/').ifBlank { "download.bin" }
        val safeName = URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
        val header = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
            "Content-Length: $size\r\nContent-Disposition: attachment; filename*=UTF-8''$safeName\r\n" +
            "Connection: close\r\nCache-Control: no-store\r\n\r\n"
        var process: Process? = null
        try {
            process = ProcessBuilder("su", "0", "sh", "-c", "cat '$safePath'")
                .redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null"))).start()
            val output = socket.getOutputStream()
            output.write(header.toByteArray(Charsets.UTF_8))
            val buffer = ByteArray(16 * 1024)
            var sent = 0L
            process.inputStream.use { input ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    sent += count
                }
            }
            output.flush()
            if (!process.waitFor(10, TimeUnit.MINUTES) || process.exitValue() != 0 || sent != size) {
                process.destroyForcibly()
            }
        } catch (_: Exception) {
            try { process?.destroyForcibly() } catch (_: Exception) { }
        }
    }

    private fun readRootFile(rawPath: String): Pair<String, ByteArray>? {
        if (rawPath.length !in 2..512 || !rawPath.startsWith("/") ||
            rawPath.any { it == '\u0000' || it == '\n' || it == '\r' || it == '\t' } ||
            rawPath.split("/").any { it == ".." }) return null
        val safePath = rawPath.replace("'", "'\\''")
        val script = "p='$safePath'; [ -f \"\$p\" ] || exit 3; " +
            "size=\$(stat -c '%s' \"\$p\" 2>/dev/null) || exit 4; " +
            "[ \"\$size\" -le 5242880 ] || exit 5; " +
            "base64 \"\$p\" | tr -d '\\n'"
        val encoded = runRootShellCapture(script, 7_000_000) ?: return null
        return try {
            val name = rawPath.substringAfterLast('/').ifBlank { "download.bin" }
            name to Base64.decode(encoded, Base64.DEFAULT)
        } catch (_: Exception) { null }
    }

    /**
     * Open a user-storage file in its normal Android handler. Non-APK content is
     * streamed through a root-backed, read-only ContentProvider so scoped storage
     * does not force a full file copy into app cache or RAM.
     */
    private fun openFileOnTv(rawPath: String): JSONObject {
        if (rawPath.length !in 1..512 ||
            rawPath.any { it == '\u0000' || it == '\n' || it == '\r' || it == '\t' } ||
            rawPath.split("/").any { it == ".." }) {
            return JSONObject().put("ok", false).put("message", "Недопустимый путь")
        }
        return try {
            val file = java.io.File(rawPath).canonicalFile
            val root = java.io.File("/storage/emulated/0").canonicalFile
            if (file.path == root.path || !file.path.startsWith(root.path + java.io.File.separator)) {
                return JSONObject().put("ok", false).put("message", "Открывать можно только файлы пользовательского хранилища")
            }
            val safePath = "'" + file.path.replace("'", "'\\''") + "'"
            if (runRootOutput("test -f $safePath && echo OK")?.trim() != "OK") {
                return JSONObject().put("ok", false).put("message", "Файл не найден или недоступен")
            }
            if (file.extension.equals("apk", true)) {
                val latch = CountDownLatch(1)
                var installMessage = "Не удалось запустить системный установщик."
                ApkTransferManager.requestInstallFile(this, file) { message ->
                    installMessage = message
                    latch.countDown()
                }
                val completed = try { latch.await(45, TimeUnit.SECONDS) } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    false
                }
                return JSONObject().put("ok", completed)
                    .put("message", if (completed) installMessage else "Установщик не ответил вовремя. Проверь телевизор.")
            }
            val mime = MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT)) ?: "application/octet-stream"
            val uri = RootFileProvider.createUri(this, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            JSONObject().put("ok", true).put("message", "Открываю на ТВ: ${file.name}")
        } catch (error: Exception) {
            JSONObject().put("ok", false)
                .put("message", "Не удалось открыть файл: ${error.message ?: error.javaClass.simpleName}")
        }
    }

    private fun respondDownload(socket: Socket, filename: String, bytes: ByteArray) {
        val safeName = java.net.URLEncoder.encode(filename, "UTF-8").replace("+", "%20")
        val header = "HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\n" +
            "Content-Length: \${bytes.size}\r\nContent-Disposition: attachment; filename*=UTF-8''$safeName\r\n" +
            "Connection: close\r\nCache-Control: no-store\r\n\r\n"
        socket.getOutputStream().apply {
            write(header.toByteArray(Charsets.UTF_8))
            write(bytes)
            flush()
        }
    }

    private fun listRootDirectory(rawPath: String): JSONObject {
        if (rawPath.length !in 1..512 || !rawPath.startsWith("/") ||
            rawPath.any { it == '\u0000' || it == '\n' || it == '\r' || it == '\t' } ||
            rawPath.split("/").any { it == ".." }) {
            return JSONObject().put("ok", false).put("message", "Недопустимый путь")
        }
        val safePath = rawPath.replace("'", "'\\''")
        val script = "p='$safePath'; [ -d \"\$p\" ] || exit 3; cd \"\$p\" || exit 4; " +
            "printf 'DIR\\t%s\\n' \"\$PWD\"; " +
            "for e in ./* ./.[!.]* ./..?*; do [ -e \"\$e\" ] || [ -L \"\$e\" ] || continue; " +
            "n=\"\${e#./}\"; [ -d \"\$e\" ] && t=d || t=f; " +
            "s=\$(stat -c '%s' \"\$e\" 2>/dev/null); " +
            "b=\$(printf '%s' \"\$n\" | base64 | tr -d '\\n'); " +
            "printf 'ENTRY\\t%s\\t%s\\t%s\\n' \"\$b\" \"\$t\" \"\${s:-0}\"; done"
        val output = runRootShellCapture(script, 1_500_000)
            ?: return JSONObject().put("ok", false).put("message", "Не удалось прочитать каталог (root/путь недоступен)")
        val entries = org.json.JSONArray()
        var canonicalPath = rawPath
        output.lineSequence().forEach { line ->
            val fields = line.split("\t")
            if (fields.firstOrNull() == "DIR" && fields.size >= 2) canonicalPath = fields[1]
            if (fields.firstOrNull() == "ENTRY" && fields.size >= 4) {
                try {
                    val name = String(Base64.decode(fields[1], Base64.DEFAULT), Charsets.UTF_8)
                    if (name.isNotBlank() && name.none { it.isISOControl() }) {
                        entries.put(JSONObject().put("name", name).put("directory", fields[2] == "d")
                            .put("size", fields[3].toLongOrNull() ?: 0L))
                    }
                } catch (_: Exception) { }
            }
        }
        val parent = if (canonicalPath == "/") "/" else canonicalPath.substringBeforeLast('/', "").ifEmpty { "/" }
        return JSONObject().put("ok", true).put("path", canonicalPath).put("parent", parent).put("entries", entries)
    }

    private fun runRootShellCapture(command: String, maxBytes: Int): String? {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command).redirectErrorStream(true).start()
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            val input = process.inputStream
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > maxBytes) {
                    process.destroyForcibly()
                    return null
                }
                output.write(buffer, 0, count)
            }
            if (!process.waitFor(6, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() == 0) output.toString("UTF-8") else null
        } catch (_: Exception) { null }
    }


    /**
     * Persistent ADB Remote input helper. One app_process VM handles key, text and
     * touchscreen events instead of starting a fresh "input" process for every event.
     * The real SOURCE_MOUSE cursor remains handled by RootMouseInjector.
     */
    private fun sendAdbInputCommand(command: String): Boolean = synchronized(adbInputLock) {
        if (!ensureAdbInputServerLocked()) return@synchronized false
        val writer = adbInputWriter ?: return@synchronized false
        val responses = adbInputResponses ?: return@synchronized false
        // Drop only stale acknowledgements before sending this command.
        while (responses.poll() != null) { }
        try {
            writer.write(command)
            writer.newLine()
            writer.flush()
            val reply = responses.poll(1500, TimeUnit.MILLISECONDS)
            when {
                reply == "OK" -> {
                    lastAdbInputError = ""
                    true
                }
                reply?.startsWith("ERR") == true -> {
                    lastAdbInputError = reply.take(200)
                    stopAdbInputServerLocked()
                    false
                }
                else -> {
                    lastAdbInputError = if (reply == null) "ADB_INPUT_ACK_TIMEOUT" else "ADB_INPUT_BAD_REPLY:$reply"
                    stopAdbInputServerLocked()
                    false
                }
            }
        } catch (error: Exception) {
            lastAdbInputError = "ADB_INPUT_IO:" + (error.message ?: error.javaClass.simpleName).take(140)
            stopAdbInputServerLocked()
            false
        }
    }

    private fun ensureAdbInputServerLocked(): Boolean {
        val existing = adbInputProcess
        if (existing?.isAlive == true && adbInputWriter != null) return true
        stopAdbInputServerLocked()
        return try {
            val apkPath = applicationInfo.sourceDir
            val safeApkPath = apkPath.replace("'", "'\\''")
            val command = "CLASSPATH='$safeApkPath' /system/bin/app_process /system/bin local.adbremote.helper.Main input"
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true).start()
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val responses = LinkedBlockingQueue<String>()
            val readerThread = Thread({
                try {
                    while (true) {
                        val line = reader.readLine() ?: break
                        responses.offer(line)
                    }
                } catch (_: Exception) { }
            }, "radik-adb-input-reader").apply { isDaemon = true; start() }
            val ready = responses.poll(3, TimeUnit.SECONDS)
            if (ready != "READY") {
                lastAdbInputError = ready ?: "ADB_INPUT_READY_TIMEOUT"
                process.destroyForcibly()
                return false
            }
            adbInputProcess = process
            adbInputWriter = BufferedWriter(java.io.OutputStreamWriter(process.outputStream, Charsets.UTF_8))
            adbInputResponses = responses
            true
        } catch (error: Exception) {
            lastAdbInputError = "ADB_INPUT_START:" + (error.message ?: error.javaClass.simpleName).take(120)
            stopAdbInputServerLocked()
            false
        }
    }

    private fun stopAdbInputServerLocked() {
        try {
            adbInputWriter?.apply { write("Q"); newLine(); flush(); close() }
        } catch (_: Exception) { }
        try { adbInputProcess?.waitFor(250, TimeUnit.MILLISECONDS) } catch (_: Exception) { }
        try { adbInputProcess?.destroy() } catch (_: Exception) { }
        adbInputWriter = null
        adbInputResponses = null
        adbInputProcess = null
    }

    private fun executeText(value: String): Boolean {
        val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isEmpty() || normalized.length > 512 ||
            normalized.any { it == '\u0000' || (it.isISOControl() && it != '\n' && it != '\t') }) {
            return false
        }
        // Prefer the active Radiq InputConnection (full Unicode, including Cyrillic).
        if (RadikRemoteIpc.deliver(this, "commit", normalized)) return true

        // If the stock IME is selected, activate the hidden Radiq IME once and retry.
        if (ensureRadiqKeyboardSelected()) {
            try { Thread.sleep(350L) } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
            if (RadikRemoteIpc.deliver(this, "commit", normalized)) return true
        }

        // Last-resort key injection for apps that do not expose an InputConnection.
        val encoded = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val shell = "input text \"$(printf '%s' '$encoded' | base64 -d)\""
        return sendAdbInputCommand("T $encoded") || runRootShellCommand(shell)
    }

    private fun ensureRadiqKeyboardSelected(): Boolean {
        val component = "com.radik.launcher.tv/com.lighttv.launcher.RadiqKeyboardService"
        val script = "component='$component'; " +
            "enabled=\$(settings get secure enabled_input_methods 2>/dev/null); " +
            "[ \"\$enabled\" = 'null' ] && enabled=''; " +
            "case \":\$enabled:\" in *\":\$component:\"*) ;; " +
            "*) settings put secure enabled_input_methods \"\${enabled:+\$enabled:}\$component\" || exit 1;; esac; " +
            "settings put secure default_input_method \"\$component\" || exit 1; " +
            "[ \"\$(settings get secure default_input_method 2>/dev/null)\" = \"\$component\" ]"
        return runRootShellCommand(script)
    }

    private fun runRootShellCommand(command: String): Boolean {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            if (!process.waitFor(4, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                false
            } else process.exitValue() == 0
        } catch (_: Exception) { false }
    }

    private fun runInputCommand(args: List<String>): Boolean {
        return try {
            // Match the confirmed root-shell form used by the file manager:
            // "su 0 sh -c <command>". Arguments are restricted by callers to
            // numeric key codes or validated text, then safely single-quoted.
            val command = (listOf("input") + args).joinToString(" ") { value ->
                "'" + value.replace("'", "'\\''") + "'"
            }
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return false
            }
            finished && process.exitValue() == 0
        } catch (_: Exception) { false }
    }

    private fun respond(socket: Socket, code: Int, type: String, body: String) {
        respondBytes(socket, code, type, body.toByteArray(Charsets.UTF_8))
    }

    private fun respondBytes(socket: Socket, code: Int, type: String, bytes: ByteArray) {
        val reason = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 409 -> "Conflict"; 503 -> "Service Unavailable"; else -> "Not Found" }
        val header = "HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n"
        socket.getOutputStream().apply { write(header.toByteArray(Charsets.UTF_8)); write(bytes); flush() }
    }

    /**
     * Standalone Gemini file workspace for Safari and the TV WebView.
     * It reuses the same authenticated server and file-operation API, but removes
     * the remote-control surface from the rendered page.
     */
    private fun filesHtml(): String {
        val standaloneCss = """
body{max-width:1180px!important;padding:calc(12px + env(safe-area-inset-top)) 16px calc(18px + env(safe-area-inset-bottom))!important}
.status,.haptic-switch,.haptic-label,.tabs,#remote-panel,#apps-panel,#terminal-panel{display:none!important}
#files-panel{display:block!important;width:100%;margin:0 auto}
.files-standalone-header{display:flex;align-items:center;justify-content:space-between;gap:12px;margin:4px 0 16px;padding:12px 16px;border:1px solid rgba(255,255,255,.18);border-radius:20px;background:rgba(255,255,255,.08);backdrop-filter:blur(20px)}
.files-standalone-header strong{font-size:20px;letter-spacing:.3px}
.files-standalone-header a{color:#fff;text-decoration:none;padding:10px 14px;border-radius:14px;background:linear-gradient(135deg,#0a84ff,#426dff);font-size:13px;font-weight:700}
#files-panel .files-workspace{display:grid;grid-template-columns:minmax(0,1fr) minmax(230px,300px);gap:14px;align-items:start}
#files-panel .files-info{position:sticky;top:10px;transform:none;width:auto;max-height:75vh;box-shadow:none!important}
@media(max-width:700px){body{padding-left:10px!important;padding-right:10px!important}.files-standalone-header{padding:10px 12px}.files-standalone-header strong{font-size:17px}#files-panel .files-workspace{display:block}#files-panel .files-info{position:fixed;left:50%;top:50%;transform:translate(-50%,-50%);width:min(92vw,460px);max-height:82dvh}}
"""
        return remoteHtml()
            .replace("</style><body>", standaloneCss + "</style><body>")
            .replace("<input class=\"haptic-switch\"",
                "<header class=\"files-standalone-header\"><strong>RADIK · ФАЙЛЫ</strong><a href=\"/?k=$token\">← К пульту</a></header><input class=\"haptic-switch\"")
            .replace("<title>Radik Spatial</title>", "<title>Radik · Файлы</title>")
    }

    private fun remoteHtml(): String = """
<!doctype html><html lang="ru" data-theme="${RadikThemeManager.current(this).id}"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="theme-color" content="#060b19">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-title" content="Radik Spatial">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="mobile-web-app-capable" content="yes">
<link rel="manifest" href="/manifest.webmanifest?k=$token">
<title>Radik Spatial</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#000;color:#fff;font:16px -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;padding:16px;max-width:560px;margin:auto}
.status{font-size:12px;color:#98989d;min-height:16px;margin:0 0 8px;text-align:center}
.screen-panel{margin:10px 0 16px;padding:12px;background:#1c1c1e;border:1px solid #38383a;border-radius:16px}
button{border:0;border-radius:13px;background:#0a84ff;color:#fff;font-size:15px;min-height:52px;padding:10px 12px;touch-action:manipulation}
button:focus,button:focus-visible,.tab:focus{outline:3px solid #0a84ff;outline-offset:3px}
button:active{filter:brightness(1.08)}
.tabs{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px;margin:8px 0 14px}
.tabs .tab{background:#2c2c2e;min-height:44px;padding:6px 3px;font-size:12px;font-weight:600;border-radius:12px}
.tabs .tab.active{background:#0a84ff}
#terminal-panel,#apps-panel,#files-panel{display:none}
.manage-card{background:#1c1c1e;border:1px solid #505050;border-radius:14px;padding:12px;margin:10px 0}
.manage-card input{width:100%;min-height:46px;border:1px solid #606060;border-radius:14px;background:#141414;color:#fff;padding:10px;font-size:14px}
.manage-list{display:grid;gap:8px;margin-top:10px}
.manage-row{display:grid;grid-template-columns:minmax(0,1fr);align-items:stretch;gap:8px;background:#141414;border:1px solid #484848;border-radius:14px;padding:10px;min-height:58px}
.manage-row:focus,.manage-row:focus-within{outline:3px solid #0a84ff;outline-offset:1px;border-color:#0a84ff}
.manage-row.selected{background:#202e45;border-color:#0a84ff;box-shadow:inset 5px 0 #0a84ff}
.manage-row .meta{min-width:0;overflow-wrap:anywhere;font-size:14px}
.manage-row .meta strong{display:block;overflow-wrap:anywhere;line-height:1.3}
.manage-row small{display:block;color:#bebebe;font-size:11px;margin-top:4px}
.manage-row button{min-height:42px;padding:7px 10px;font-size:12px;flex-shrink:0}
.app-row{grid-template-columns:minmax(0,1fr) auto auto;align-items:center;gap:8px}
.app-row .meta{min-width:0;overflow:hidden}
.app-row .meta strong{white-space:nowrap;overflow:hidden;text-overflow:ellipsis;overflow-wrap:normal}
.app-row .app-favorite{width:44px;min-width:44px;padding:0;background:#2c2c2e;color:#ffd60a;border:1px solid #48484d;font-size:21px}
.app-row .app-launch{min-width:76px}
.manage-actions{display:grid;grid-template-columns:1fr 1fr;gap:7px;margin-top:8px}
.manage-actions button{min-height:44px}
#files-panel .manage-card{background:#101f2a;border-color:#505050}
.files-head{display:flex;align-items:center;justify-content:space-between;gap:8px;margin-bottom:10px}
.files-head strong{font-size:19px;letter-spacing:.2px}
.files-tag{font-size:10px;font-weight:800;letter-spacing:1px;color:#000000;background:#0a84ff;padding:6px 9px;border-radius:3px}
.files-toolbar{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:7px}
.files-toolbar button,.files-toolbar input{min-height:46px}
.files-crumb{font-size:11px;color:#bebebe;overflow-wrap:anywhere;margin:8px 0}
.files-categories{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:7px;margin:10px 0}
.files-category{min-height:68px!important;border-radius:14px!important;text-align:left;padding:9px!important;font-weight:800;font-size:13px!important;border:2px solid transparent!important}
.files-category span{display:block;font-size:10px;font-weight:500;opacity:.85;margin-top:4px}
.files-category.active{outline:3px solid #fff;outline-offset:1px;border-color:#000000!important}
.files-category[data-category="video"]{background:#0a84ff}
.files-category[data-category="photo"]{background:#aa00ff}
.files-category[data-category="music"]{background:#0a84ff}
.files-category[data-category="apk"]{background:#fa6800}
.files-category[data-category="docs"]{background:#0050ef}
.files-category[data-category="all"]{background:#505050}
.files-category[data-category="folders"]{background:#0a84ff}
.files-workspace{display:block}
.files-list-pane,.files-info{min-width:0;background:#141414;border:1px solid #484848;border-radius:14px;padding:9px}
.files-info{display:none;position:fixed;z-index:2000;left:50%;top:50%;transform:translate(-50%,-50%);width:min(92vw,460px);max-height:min(82dvh,720px);overflow-y:auto;overscroll-behavior:contain;box-shadow:0 0 0 100vmax rgba(0,0,0,.76),0 12px 40px rgba(0,0,0,.55);border:2px solid #0a84ff;padding:14px}
.files-info h3{font-size:14px;margin:0 0 8px;overflow-wrap:anywhere}
.files-info p{font-size:11px;color:#bebebe;line-height:1.45;overflow-wrap:anywhere;margin:6px 0}
.files-info .files-info-icon{font-size:30px;margin-bottom:6px}
.files-info button{width:100%;margin-top:0;min-height:44px;font-size:13px;min-width:0;white-space:normal;overflow-wrap:anywhere;line-height:1.25}
.files-info-actions{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:8px;margin-top:12px}
.files-info-actions button{height:auto;padding:10px 8px}
.files-info-actions .files-action-primary{grid-column:1/-1}
.files-info-close{margin-bottom:10px}
.files-context{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:6px;margin-top:9px;width:100%}
.files-context button{min-height:42px;font-size:12px;padding:6px 4px;min-width:0;white-space:normal;line-height:1.2}
.files-selection-toolbar button{min-height:44px}
.manage-row.multi-selected{background:#202e45;border-color:#0a84ff;box-shadow:inset 4px 0 #0a84ff}
.files-info-close{background:#323232!important}
.files-info .files-action-primary{background:#0a84ff!important}
.files-empty{padding:18px 8px;color:#bebebe;font-size:12px;text-align:center}
#files-operation-status{min-height:18px;margin:8px 0}
@media(max-width:420px){.files-workspace{display:block}.files-info{position:fixed;left:50%;top:50%;width:calc(100vw - 28px);max-height:80dvh;transform:translate(-50%,-50%)}.files-info-actions{grid-template-columns:repeat(2,minmax(0,1fr))}.files-categories{grid-template-columns:repeat(3,minmax(0,1fr))}.files-category{min-height:60px!important}}
.apk-card{background:#1c1c1e;border:1px solid #505050;border-radius:14px;padding:14px}
.apk-card h3{margin:2px 0 8px;font-size:18px}
.apk-card p{color:#bebebe;font-size:13px;line-height:1.45}
.apk-card label{display:block;font-size:13px;color:#bebebe;margin:14px 0 5px}
.apk-card input{width:100%;min-height:48px;border:1px solid #606060;border-radius:14px;background:#141414;color:#fff;padding:10px;font-size:14px}
.apk-card button{width:100%;margin-top:12px;font-weight:600}
#apk-download{background:#0a84ff}
#apk-install{background:#0050ef}
#apk-result{white-space:pre-wrap;overflow-wrap:anywhere;color:#ffffff;font-size:12px;line-height:1.5;margin-top:12px}
.apk-note{font-size:11px!important}

#screen-toggle{display:block;width:100%;min-height:42px;padding:12px;background:#0a84ff;border-radius:14px;text-align:center;font-weight:600;color:#fff}
#screen-toggle.off{background:#0050ef}
.screen-toolbar{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:6px;margin-top:8px}
.screen-toolbar button{min-height:42px;padding:7px 4px;font-size:13px;background:#0050ef}
.screen-frame{display:none;position:relative;width:100%;aspect-ratio:16/9;max-height:48vh;overflow:hidden;background:#000;margin-top:9px;border-radius:14px;touch-action:none;user-select:none;-webkit-user-select:none}
#screen{display:block;width:100%;height:100%;object-fit:contain;margin:0;transform-origin:center center;pointer-events:none;will-change:transform}
#screen-video{display:none;width:100%;height:100%;object-fit:contain;margin:0;transform-origin:center center;pointer-events:none;background:#000;will-change:transform}
.screen-pointer-layer{position:absolute;inset:0;pointer-events:none;transform-origin:center center;will-change:transform;z-index:4}
.screen-pointer{position:absolute;width:18px;height:18px;border:2px solid #fff;background:#1689c7;border-radius:50%;box-shadow:0 0 0 5px #1689c744,0 1px 5px #000;transform:translate(-50%,-50%);display:none!important} /* Hidden: keep pointer input logic, remove the blue visual marker from the mirrored screen. */
.screen-frame.expanded{display:block;position:fixed;inset:8px;width:auto;height:auto;max-height:none;aspect-ratio:auto;z-index:1000;border:1px solid #606060;box-shadow:0 0 0 9999px rgba(0,0,0,.92)}
.screen-workspace{display:block;min-width:0}
.terminal-card{display:flex;flex-direction:column;gap:10px}
.terminal-card h3{margin:0;font-size:19px}
.terminal-card p{margin:0;color:#bebebe;font-size:12px;line-height:1.45}
#terminal-output{height:clamp(260px,48vh,520px);min-height:220px;overflow:auto;margin:0;padding:10px;background:#080808;border:1px solid #484848;border-radius:14px;color:#ffffff;font:11px/1.45 ui-monospace,SFMono-Regular,monospace;white-space:pre-wrap;overflow-wrap:anywhere}
.terminal-actions{display:grid;grid-template-columns:1fr 1fr;gap:8px}
.terminal-actions button{min-height:48px;font-size:12px;font-weight:700}
#terminal-copy-last{background:#0a84ff}
#terminal-copy-all{background:#0050ef}
#remote-text{width:100%;min-width:0;min-height:50px;border:1px solid #0a84ff;border-radius:14px;background:#141414;color:#fff;padding:9px;font-size:15px;outline:none}
#remote-text:focus{border-color:#0a84ff;box-shadow:0 0 0 2px #0a84ff55}
#terminal-bridge-status,#terminal-copy-status{font-size:11px;line-height:1.4;color:#bebebe;overflow-wrap:anywhere}
.terminal-root-toggle{display:flex;align-items:center;gap:9px;color:#ffcc66;font-size:13px;padding:4px 2px}
#terminal-root{width:20px;height:20px;accent-color:#ff9500}
#terminal-run{width:100%;font-weight:700;background:#0a84ff;min-height:50px}
#terminal-copy-buffer{display:none;width:100%;min-height:120px;background:#080808;color:#fff;border:1px solid #0a84ff;border-radius:14px;padding:8px;font:11px/1.4 ui-monospace,monospace}
@media(max-width:420px){#terminal-output{font-size:10px;min-height:220px}.terminal-actions button{font-size:11px;padding:7px 4px}#remote-text{font-size:14px;padding:8px}}
.screen-collapse{display:none;position:fixed;top:calc(env(safe-area-inset-top) + 12px);right:calc(env(safe-area-inset-right) + 12px);z-index:1100;min-height:50px;padding:10px 16px;background:#e51400;font-weight:700;box-shadow:0 2px 14px rgba(0,0,0,.45)}
.screen-frame.expanded .screen-collapse{display:flex;align-items:center;justify-content:center}
.text-panel{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px;margin:12px 0 18px;padding:10px;background:#1c1c1e;border:1px solid #505050;border-radius:14px}
.text-panel input{min-width:0;width:100%;min-height:52px;border:1px solid #606060;border-radius:14px;background:#141414;color:#fff;padding:10px 12px;font-size:16px}
.text-panel button{min-width:104px;background:#0a84ff;font-weight:700}
#screen-status{font-size:11px;color:#bebebe;padding-top:7px}
.modebar{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:10px 0}
.modebar button{font-weight:700;background:#2c2c2e}
.modebar button.active{background:#0a84ff;outline:2px solid #35c8b0}
.mode-status{text-align:center;color:#bebebe;font-size:12px;margin:4px 0 8px}
.cinema-pad{height:190px;border:2px solid #0a84ff;border-radius:10px;background:linear-gradient(145deg,#151515,#000000);touch-action:none;user-select:none;-webkit-user-select:none;position:relative;display:flex;align-items:center;justify-content:center;text-align:center;color:#bebebe;margin:8px 0 14px}
.cinema-pad small{display:block;font-size:12px}
.cinema-pad{border-color:#0a84ff;background:linear-gradient(145deg,#151515,#000000)}
.cinema-pad:after{content:"НАЗАД  ←     ПАУЗА     →  ВПЕРЁД";position:absolute;bottom:12px;font-size:10px;color:#bebebe;pointer-events:none}
#cinema-hint{font-size:11px;color:#bebebe;text-align:center;margin:0 0 12px}
#cinema-pad{display:none}
.dpad{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin:14px 0 18px}
.dpad button{min-height:62px;font-size:22px;font-weight:700;background:#0050ef}
.dpad .ok{background:#0a84ff;font-size:17px}
.dpad span{display:block;min-height:62px}
.controls{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:10px}
.controls button{min-height:60px;font-size:15px;font-weight:600}
.controls .power{background:#e51400;grid-column:1/-1}
.controls .volume{background:#0050ef}
.controls .extra{background:#323232}
.install-tip{display:none}
/* Hidden native iOS switch for a short system haptic tick in supported Safari versions. */
.haptic-switch,.haptic-label{position:fixed;left:-100px;top:-100px;width:1px;height:1px;opacity:0;pointer-events:none}

@media(max-width:360px){body{padding:12px}.controls,.dpad{gap:7px}.controls button,.dpad button{font-size:14px;min-height:56px}}
/* Fixed dark appearance for the entire Safari remote, independent of iOS theme. */
:root{color-scheme:dark}
body{background:#000!important;color:#f5f5f7!important}
.status{color:#98989d!important}
.screen-panel,.manage-card,.manage-row{background:#1c1c1e!important;color:#f5f5f7!important;border-color:#38383a!important}
.manage-card input,.text-panel input,#remote-text{background:#141414!important;color:#fff!important;border-color:#48484d!important}
.tabs .tab{background:#2c2c2e!important;color:#f5f5f7!important}
.tabs .tab.active{background:#0a84ff!important;color:#fff!important}
.manage-row small,.files-crumb{color:#98989d!important}
 
/* Apple Files-inspired file workspace; follows the iPhone's light/dark appearance. */
#files-panel{color-scheme:light dark}
#files-panel .manage-card{background:var(--files-bg);color:var(--files-text);border-color:var(--files-line)}
#files-panel .files-list-pane,#files-panel .files-info{background:var(--files-card);border-color:var(--files-line);color:var(--files-text)}
#files-panel .files-info p{color:var(--files-secondary)}
#files-panel .files-head strong{color:var(--files-text)}
#files-panel .files-crumb{color:var(--files-secondary)}
#files-panel .files-toolbar input{background:var(--files-card);color:var(--files-text);border-color:var(--files-line)}
#files-panel .files-toolbar button{background:var(--files-blue);color:#fff}
#files-panel .files-categories{display:flex;gap:7px;overflow-x:auto;padding:2px 2px 8px;scrollbar-width:none}
#files-panel .files-category{flex:0 0 auto;min-height:36px!important;border-radius:18px!important;padding:7px 13px!important;background:var(--files-chip)!important;color:var(--files-text);border:1px solid var(--files-line)!important;font-size:12px!important;font-weight:600}
#files-panel .files-category span{display:none}
#files-panel .files-category.active{background:var(--files-blue)!important;color:#fff!important;border-color:var(--files-blue)!important;outline:0}
#files-panel .files-workspace{display:block}
#files-panel .files-list-pane{padding:0 10px}
#files-panel .manage-row{display:grid;grid-template-columns:minmax(0,1fr);gap:7px;background:var(--files-card);border:0;border-bottom:1px solid var(--files-line);border-radius:0;padding:12px 8px;min-height:64px;color:var(--files-text)}
#files-panel .manage-row .meta strong{color:var(--files-text);font-size:14px}
#files-panel .manage-row small{color:var(--files-secondary)}
#files-panel .files-context{display:flex;gap:7px;margin-top:3px}
#files-panel .files-context button{min-height:34px;background:var(--files-chip);color:var(--files-blue);border:1px solid var(--files-line);border-radius:10px;font-size:11px}
#files-panel .manage-row.selected,#files-panel .manage-row.multi-selected{background:var(--files-selected);border-color:var(--files-blue);box-shadow:inset 3px 0 var(--files-blue)}
#files-panel .files-info{background:var(--files-card);color:var(--files-text);border:1px solid var(--files-line);box-shadow:0 18px 50px #0003}
#files-panel .files-info-close{background:var(--files-chip)!important;color:var(--files-text)}
#files-panel .files-info .files-action-primary{background:var(--files-blue)!important;color:#fff}
#files-panel .files-empty{color:var(--files-secondary)}
#files-panel #files-operation-status{color:var(--files-secondary)}
:root{--files-bg:#f2f2f7;--files-card:#fff;--files-text:#1c1c1e;--files-secondary:#8e8e93;--files-line:#d1d1d6;--files-blue:#007aff;--files-chip:#e5e5ea;--files-selected:#eaf3ff}
@media(prefers-color-scheme:dark){:root{--files-bg:#000;--files-card:#1c1c1e;--files-text:#f5f5f7;--files-secondary:#98989d;--files-line:#38383a;--files-blue:#0a84ff;--files-chip:#2c2c2e;--files-selected:#142b45}}
/* Radik Files: fixed dark iOS Files appearance, independent of iPhone appearance. */
#files-panel{color-scheme:dark;background:#000;color:#f5f5f7}
#files-panel .manage-card{background:#1c1c1e!important;border:1px solid #38383a!important;border-radius:16px!important;padding:14px!important}
#files-panel .files-head strong{font-size:22px;font-weight:700;color:#f5f5f7}
#files-panel .files-tag{background:transparent;color:#0a84ff;padding:0;border-radius:0;letter-spacing:.2px;font-size:11px}
#files-panel .files-toolbar input,#files-panel #files-search{background:#2c2c2e!important;color:#f5f5f7!important;border:1px solid #38383a!important;border-radius:12px!important}
#files-panel .files-toolbar button,#files-panel .manage-actions button,#files-panel .files-selection-toolbar button{background:#2c2c2e!important;color:#0a84ff!important;border:1px solid #38383a!important;border-radius:12px!important}
#files-panel .files-crumb{color:#98989d;font-size:12px}
#files-panel .files-categories{display:flex;gap:7px;overflow-x:auto;padding:2px 2px 8px;scrollbar-width:none}
#files-panel .files-category{flex:0 0 auto;min-height:36px!important;border-radius:18px!important;padding:7px 13px!important;background:#2c2c2e!important;color:#f5f5f7!important;border:1px solid #38383a!important;font-size:12px!important;font-weight:600}
#files-panel .files-category span{display:none}
#files-panel .files-category.active{background:#0a84ff!important;color:#fff!important;border-color:#0a84ff!important;outline:0}
#files-panel .files-list-pane{background:#1c1c1e!important;border:1px solid #38383a!important;border-radius:14px!important;padding:0 12px!important}
#files-panel .manage-list{gap:0!important;margin-top:0}
#files-panel .manage-row{display:flex!important;align-items:center;justify-content:space-between;gap:10px;background:#1c1c1e!important;border:0!important;border-bottom:1px solid #38383a!important;border-radius:0!important;padding:13px 4px!important;min-height:64px;color:#f5f5f7!important;box-shadow:none!important}
#files-panel .manage-row:last-child{border-bottom:0!important}
#files-panel .manage-row .meta{flex:1;min-width:0}
#files-panel .manage-row .meta strong{display:block;color:#f5f5f7!important;font-size:14px;font-weight:500;line-height:1.35;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;overflow-wrap:normal;word-break:normal;max-width:100%}
#files-panel .manage-row .meta{min-width:0;flex:1 1 auto;overflow:hidden}
#files-panel .files-context{flex:0 0 auto;min-width:40px}
#files-panel .manage-row:after{display:none!important}
#files-panel .manage-row small{color:#98989d!important;font-size:11px}
#files-panel .manage-row:after{content:"›";color:#8e8e93;font-size:25px;line-height:1}
#files-panel .files-context{display:flex;gap:5px;margin:0}
#files-panel .files-context button{min-height:32px!important;width:32px!important;padding:0!important;border-radius:50%!important;background:#2c2c2e!important;color:#0a84ff!important;border:1px solid #38383a!important;font-size:17px!important}
#files-panel .files-info{background:#1c1c1e!important;color:#f5f5f7!important;border:1px solid #48484a!important;box-shadow:0 18px 50px #000b!important}
#files-panel .files-info h3{color:#f5f5f7}
#files-panel .files-info p{color:#98989d!important}
#files-panel .files-info button{background:#2c2c2e;color:#f5f5f7;border:1px solid #38383a;border-radius:12px}
#files-panel .files-info .files-action-primary{background:#0a84ff!important;color:#fff!important;border-color:#0a84ff!important}
#files-panel .files-empty,#files-panel #files-operation-status{color:#98989d!important}
#files-panel .manage-row.multi-selected{background:#142b45!important;box-shadow:inset 3px 0 #0a84ff!important}
#files-panel .files-info-close{background:#2c2c2e!important;color:#f5f5f7!important}
.files-picker-backdrop{position:fixed;inset:0;z-index:3000;background:#000b;display:flex;align-items:center;justify-content:center;padding:14px}
.files-picker-backdrop[hidden]{display:none!important}
.files-picker-dialog{width:min(100%,520px);max-height:88dvh;display:flex;flex-direction:column;gap:10px;background:#1c1c1e;border:1px solid #48484d;border-radius:18px;padding:14px;box-shadow:0 18px 60px #000b}
.files-picker-title{font-size:18px;font-weight:700}
.files-picker-path{font-size:11px;color:#98989d;overflow-wrap:anywhere}
.files-picker-list{min-height:100px;overflow:auto;overscroll-behavior:contain;border:1px solid #38383a;border-radius:12px;padding:4px}
.files-picker-item{display:flex;align-items:center;gap:10px;width:100%;min-height:48px;text-align:left;background:transparent;color:#f5f5f7;border-bottom:1px solid #38383a;border-radius:0;padding:8px}
.files-picker-item:last-child{border-bottom:0}
.files-picker-actions{display:grid;grid-template-columns:1fr 1.4fr;gap:8px}
.files-picker-actions button{min-height:46px}
.files-picker-actions .files-picker-confirm{background:#0a84ff;color:#fff}

/* Adaptive Apple Files presentation: automatic/light/dark and list/grid views. */
#files-panel{--rf-bg:#f2f2f7;--rf-card:#fff;--rf-text:#1c1c1e;--rf-muted:#8e8e93;--rf-line:#d1d1d6;--rf-chip:#e5e5ea;--rf-selected:#eaf3ff;--rf-blue:#007aff;color-scheme:light dark;background:var(--rf-bg);color:var(--rf-text)}
@media(prefers-color-scheme:dark){#files-panel:not([data-theme="light"]){--rf-bg:#000;--rf-card:#1c1c1e;--rf-text:#f5f5f7;--rf-muted:#98989d;--rf-line:#38383a;--rf-chip:#2c2c2e;--rf-selected:#142b45;--rf-blue:#0a84ff}}
#files-panel[data-theme="dark"]{--rf-bg:#000;--rf-card:#1c1c1e;--rf-text:#f5f5f7;--rf-muted:#98989d;--rf-line:#38383a;--rf-chip:#2c2c2e;--rf-selected:#142b45;--rf-blue:#0a84ff;color-scheme:dark}
#files-panel[data-theme="light"]{--rf-bg:#f2f2f7;--rf-card:#fff;--rf-text:#1c1c1e;--rf-muted:#8e8e93;--rf-line:#d1d1d6;--rf-chip:#e5e5ea;--rf-selected:#eaf3ff;--rf-blue:#007aff;color-scheme:light}
#files-panel .manage-card,#files-panel .files-list-pane,#files-panel .files-info{background:var(--rf-card)!important;color:var(--rf-text)!important;border-color:var(--rf-line)!important}
#files-panel .manage-card{background:var(--rf-bg)!important}
#files-panel .files-head strong,#files-panel .files-info h3,#files-panel .manage-row .meta strong{color:var(--rf-text)!important}
#files-panel .files-crumb,#files-panel .manage-row small,#files-panel .files-info p,#files-panel .files-empty,#files-panel #files-operation-status{color:var(--rf-muted)!important}
#files-panel .files-toolbar input,#files-panel #files-search{background:var(--rf-card)!important;color:var(--rf-text)!important;border-color:var(--rf-line)!important}
#files-panel .files-toolbar button,#files-panel .manage-actions button,#files-panel .files-selection-toolbar button{background:var(--rf-chip)!important;color:var(--rf-blue)!important;border-color:var(--rf-line)!important}
#files-panel .files-category{background:var(--rf-chip)!important;color:var(--rf-text)!important;border-color:var(--rf-line)!important}
#files-panel .files-category.active{background:var(--rf-blue)!important;color:#fff!important;border-color:var(--rf-blue)!important}
#files-panel .files-list-pane{border-radius:14px!important;padding:8px!important}
#files-panel .manage-row{background:var(--rf-card)!important;border-color:var(--rf-line)!important;color:var(--rf-text)!important}
#files-panel .manage-row.multi-selected{background:var(--rf-selected)!important;border-color:var(--rf-blue)!important;box-shadow:inset 3px 0 var(--rf-blue)!important}
#files-panel .files-context button{background:var(--rf-chip)!important;color:var(--rf-blue)!important;border-color:var(--rf-line)!important}
#files-panel .files-info button{background:var(--rf-chip)!important;color:var(--rf-text)!important;border-color:var(--rf-line)!important}
#files-panel .files-info .files-action-primary{background:var(--rf-blue)!important;color:#fff!important;border-color:var(--rf-blue)!important}
#files-panel .files-picker-dialog{background:var(--rf-card);color:var(--rf-text);border-color:var(--rf-line)}
#files-panel .files-picker-path{color:var(--rf-muted)}
#files-panel .files-picker-list{border-color:var(--rf-line)}
#files-panel .files-picker-item{color:var(--rf-text);border-color:var(--rf-line)}
#files-panel .files-picker-actions button{background:var(--rf-chip);color:var(--rf-text);border:1px solid var(--rf-line);border-radius:12px}
#files-panel .files-picker-actions .files-picker-confirm{background:var(--rf-blue);color:#fff;border-color:var(--rf-blue)}
#files-panel .files-view-toolbar{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:7px}
#files-panel .files-view-toolbar button{min-width:0;padding:8px 5px;font-size:12px}
#files-panel .files-view-toolbar button[aria-pressed="true"]{background:var(--rf-blue)!important;color:#fff!important;border-color:var(--rf-blue)!important}
#files-panel .files-list-pane .manage-list.files-grid-view{display:grid!important;grid-template-columns:repeat(auto-fill,minmax(min(100%,145px),1fr));gap:9px!important;padding:2px}
#files-panel .files-grid-view .manage-row{display:flex!important;flex-direction:column!important;align-items:stretch!important;justify-content:flex-start!important;gap:10px!important;min-width:0;min-height:132px;padding:12px!important;border:1px solid var(--rf-line)!important;border-radius:14px!important}
#files-panel .files-grid-view .manage-row .meta{width:100%;flex:1 1 auto;min-width:0;overflow:visible}
#files-panel .files-grid-view .manage-row .meta strong{white-space:normal!important;overflow-wrap:anywhere;word-break:break-word}
#files-panel .files-grid-view .files-context{width:100%;justify-content:flex-end;min-width:0}
#files-panel .files-transfer-progress{display:block;width:100%;height:8px;margin:8px 0 2px;accent-color:var(--rf-blue)}
#files-panel .files-transfer-progress[hidden]{display:none}
#files-panel .files-transfer-label{min-height:16px;color:var(--rf-muted);font-size:11px}
@media(min-width:700px){#files-panel .files-workspace{display:grid;grid-template-columns:minmax(0,1fr) minmax(230px,300px);gap:12px;align-items:start}#files-panel .files-info{position:sticky;top:10px;transform:none;width:auto;max-height:70vh;box-shadow:none!important}}
@media(max-width:420px){#files-panel .files-list-pane .manage-list.files-grid-view{grid-template-columns:repeat(2,minmax(0,1fr))}#files-panel .files-grid-view .manage-row{min-height:118px}}
/* Radik iOS 0.6.4 compact remote layout */
.remote-brand{display:flex;align-items:center;justify-content:space-between;gap:8px;margin:2px 0 8px}
.remote-brand strong{font-size:21px;letter-spacing:.5px}
.remote-brand .connected{font-size:12px;color:#30d158}
#remote-panel .screen-panel{margin:8px 0 10px;padding:8px;border-radius:16px}
#remote-panel .screen-toolbar{grid-template-columns:repeat(4,minmax(0,1fr));margin-top:6px}
#remote-panel .screen-toolbar button{min-height:36px;font-size:11px}
#remote-panel .modebar{margin:6px 0}
#remote-panel .mode-status{display:none}
#remote-panel #cinema-hint{display:none}
.remote-textbar{display:grid;grid-template-columns:42px minmax(0,1fr) 48px;gap:7px;align-items:center;margin:8px 0 12px}
.remote-textbar button{min-height:44px;padding:6px;font-size:18px;border-radius:14px}
.remote-textbar input{width:100%;min-width:0;min-height:46px;border:1px solid #454550;border-radius:24px;background:#1c1c24;color:#fff;padding:0 15px;font-size:15px}
.remote-textbar #remote-send{background:#0a84ff;font-size:18px}
#remote-text-status{min-height:14px;margin:-5px 4px 5px;color:#98989d;font-size:10px}
#remote-panel .dpad{max-width:330px;margin:8px auto 12px;gap:6px}
#remote-panel .dpad button{min-height:56px;border-radius:18px;background:#252633;font-size:22px}
#remote-panel .dpad .ok{background:#0a84ff;border-radius:50%;font-size:17px}
#remote-panel .dpad span{min-height:56px}
#remote-panel .controls{grid-template-columns:repeat(3,minmax(0,1fr));gap:7px;margin-top:8px}
#remote-panel .controls button{min-height:48px;font-size:13px;border-radius:16px;padding:7px}
#remote-panel .controls .power{grid-column:auto}
#remote-panel .controls .media-row{grid-column:1/-1}
#remote-panel .controls .volume{background:#252633}
#remote-panel .controls .extra{background:#252633}
@media(max-width:390px){body{padding:10px}.remote-textbar{grid-template-columns:38px minmax(0,1fr) 44px;gap:5px}.remote-textbar input{font-size:14px}.screen-panel{padding:7px}}
/* Radik 1.0 Spatial: iOS 20 Spatial TV glass design port. */
:root{color-scheme:dark;--sp-blue:#0a84ff;--sp-glass:rgba(255,255,255,.085);--sp-line:rgba(255,255,255,.17);--sp-text:#f5f7ff}
body{background:radial-gradient(ellipse at 18% 0%,rgba(10,132,255,.28),transparent 42%),radial-gradient(ellipse at 100% 32%,rgba(90,80,210,.16),transparent 38%),linear-gradient(145deg,#060b19,#0e1b3d 52%,#04060c)!important;color:var(--sp-text)!important;max-width:760px;padding:calc(14px + env(safe-area-inset-top)) 14px calc(18px + env(safe-area-inset-bottom))}
.status{padding:9px 14px;border:1px solid var(--sp-line);border-radius:999px;background:rgba(255,255,255,.07);backdrop-filter:blur(22px);-webkit-backdrop-filter:blur(22px);color:#d9e8ff!important}
.screen-panel,.manage-card,.manage-row,.files-list-pane,.apk-card,.terminal-card{background:var(--sp-glass)!important;border:1px solid var(--sp-line)!important;border-radius:24px!important;box-shadow:0 12px 36px rgba(0,0,0,.18);backdrop-filter:blur(22px);-webkit-backdrop-filter:blur(22px)}
button{border:1px solid rgba(255,255,255,.19)!important;border-radius:18px!important;background:linear-gradient(145deg,rgba(255,255,255,.18),rgba(255,255,255,.07))!important;color:#fff!important;box-shadow:inset 0 1px 0 rgba(255,255,255,.12),0 6px 18px rgba(0,0,0,.16);font-weight:650}
button:focus,button:focus-visible,.tab:focus{outline:2px solid #fff!important;outline-offset:2px}
.tabs .tab{background:rgba(255,255,255,.09)!important;border:1px solid var(--sp-line)!important;border-radius:16px!important;backdrop-filter:blur(18px)}
.tabs .tab.active{background:linear-gradient(135deg,#0a84ff,#426dff)!important;border-color:rgba(255,255,255,.45)!important}
.manage-card input,.text-panel input,#remote-text,.apk-card input{background:rgba(5,9,20,.72)!important;border:1px solid rgba(255,255,255,.2)!important;border-radius:16px!important;color:#fff!important}
.manage-row{background:rgba(255,255,255,.055)!important;border-radius:16px!important}
.manage-row.selected,.manage-row.multi-selected{background:rgba(10,132,255,.25)!important;border-color:#5ac8fa!important;box-shadow:inset 4px 0 #5ac8fa}
.manage-row small,.files-crumb,#screen-status{color:#c3d2e8}
#remote-panel .dpad button{background:linear-gradient(145deg,rgba(255,255,255,.16),rgba(255,255,255,.055))!important;border:1px solid rgba(255,255,255,.2)!important;border-radius:20px!important}
#remote-panel .dpad .ok{background:linear-gradient(145deg,#39a5ff,#075bd5)!important;border:2px solid rgba(255,255,255,.7)!important;border-radius:50%!important}
#remote-panel .controls .power{background:linear-gradient(135deg,#ff514b,#c51f37)!important}
#remote-panel .controls .volume,#remote-panel .controls .extra{background:rgba(255,255,255,.1)!important}
#screen-toggle,#apk-download{background:linear-gradient(135deg,#0a84ff,#426dff)!important;border:1px solid rgba(255,255,255,.35)!important;border-radius:18px!important}
.files-info{background:rgba(8,14,30,.97)!important;border:1px solid rgba(255,255,255,.25)!important;border-radius:24px!important}
.files-category{background:rgba(255,255,255,.1)!important;border:1px solid var(--sp-line)!important;border-radius:16px!important}
.files-category.active{background:linear-gradient(135deg,#0a84ff,#426dff)!important}
#terminal-output{background:rgba(2,5,12,.9)!important;border:1px solid var(--sp-line)!important;border-radius:16px!important}
@media(max-width:390px){body{padding-left:10px;padding-right:10px}.tabs{gap:4px}.tabs .tab{font-size:11px}}


html[data-theme="classic"]{--sp-blue:#0a84ff;--sp-glass:rgba(255,255,255,.07);--sp-line:rgba(255,255,255,.14);--sp-text:#f5f7fa}
html[data-theme="classic"] body{background:linear-gradient(145deg,#05070e,#101216)!important}
html[data-theme="spatial"]{--sp-blue:#7cc4fa;--sp-glass:rgba(255,255,255,.085);--sp-line:rgba(255,255,255,.22);--sp-text:#f5f7fa}
html[data-theme="spatial"] body{background:radial-gradient(ellipse at 18% 0%,rgba(124,196,250,.25),transparent 42%),linear-gradient(145deg,#0b0f18,#172a42 52%,#050912)!important}
html[data-theme="midnight"]{--sp-blue:#4d9cff;--sp-glass:rgba(20,40,65,.78);--sp-line:rgba(77,156,255,.28);--sp-text:#f4f7ff}
html[data-theme="midnight"] body{background:radial-gradient(ellipse at 18% 0%,rgba(77,156,255,.2),transparent 42%),linear-gradient(145deg,#070b16,#10213b 52%,#03060e)!important}
html[data-theme="custom"]{--sp-blue:${RadikThemeManager.customColors(this).optString("focus","#7CC4FA")};--sp-button:${RadikThemeManager.customColors(this).optString("button","#202E40")};--sp-glass:${RadikThemeManager.customColors(this).optString("card","#1B2737")};--sp-line:${RadikThemeManager.customColors(this).optString("line","#40516A")};--sp-text:${RadikThemeManager.customColors(this).optString("text","#F5F7FA")}}
html[data-theme="custom"] body{background:${RadikThemeManager.customColors(this).optString("bg","#0B0F18")}!important;color:var(--sp-text)!important}
html[data-theme="custom"] .screen-panel,html[data-theme="custom"] .manage-card,html[data-theme="custom"] .files-card,html[data-theme="custom"] #files-panel .files-info{background:${RadikThemeManager.customColors(this).optString("card","#1B2737")}!important;border-color:var(--sp-line)!important}
html[data-theme="custom"] .status,html[data-theme="custom"] .meta,html[data-theme="custom"] small{color:${RadikThemeManager.customColors(this).optString("muted","#AAB8C9")}!important}
html[data-theme="custom"] button{background:${RadikThemeManager.customColors(this).optString("button","#202E40")}!important;color:var(--sp-text)!important}
html[data-theme="custom"] .tabs .tab.active,html[data-theme="custom"] .files-category.active{background:var(--sp-blue)!important;color:${RadikThemeManager.customColors(this).optString("text","#F5F7FA")}!important}
html[data-theme="custom"] button:focus,html[data-theme="custom"] button:focus-visible,html[data-theme="custom"] .manage-row:focus{outline-color:var(--sp-blue)!important;border-color:var(--sp-blue)!important}
html[data-theme="custom"] .manage-row,html[data-theme="custom"] .files-item{background:${RadikThemeManager.customColors(this).optString("side","#141D2B")}!important;color:var(--sp-text)!important;border-color:var(--sp-line)!important}
html[data-theme] button{background:var(--sp-blue)!important}
html[data-theme] button:focus,html[data-theme] button:focus-visible,html[data-theme] .tab:focus{outline-color:var(--sp-blue)!important}
html[data-theme] .tabs .tab{background:var(--sp-glass)!important;border-color:var(--sp-line)!important}
html[data-theme] .tabs .tab.active,html[data-theme] .files-category.active{background:var(--sp-blue)!important;color:#07111d!important}
html[data-theme] .manage-row.selected,html[data-theme] .manage-row.multi-selected{background:color-mix(in srgb,var(--sp-blue) 24%,transparent)!important;border-color:var(--sp-blue)!important;box-shadow:inset 4px 0 var(--sp-blue)!important}
html[data-theme] input,html[data-theme] textarea{border-color:var(--sp-line)!important}
#remote-panel .screen-toggle,#remote-panel #screen-toggle,#remote-panel .screen-toolbar,#remote-panel .screen-workspace{display:none!important}
#remote-panel .modebar,#remote-panel .mode-status,#remote-panel .cinema-pad,#remote-panel #cinema-hint{display:none!important}
#remote-panel .screen-panel{padding:10px!important;background:rgba(255,255,255,.055)!important;border:1px solid rgba(255,255,255,.14)!important}
.touchpad-surface{height:clamp(230px,34vh,330px);min-height:220px;position:relative;overflow:hidden;border:1px solid rgba(255,255,255,.2);border-radius:24px;background:radial-gradient(ellipse at 50% 45%,rgba(35,120,220,.22),transparent 65%),linear-gradient(145deg,#172235,#0b111c);touch-action:none;user-select:none;-webkit-user-select:none;display:flex;flex-direction:column;align-items:center;justify-content:space-between;padding:18px 12px;color:#fff}
.touchpad-instructions{display:flex;flex-direction:column;gap:6px;text-align:center;pointer-events:none}
.touchpad-instructions strong{font-size:14px;letter-spacing:2px;color:#8ecaff}
.touchpad-instructions span{font-size:12px;color:#d4deed}
.touchpad-dot{position:absolute;width:18px;height:18px;left:50%;top:50%;border:2px solid #fff;border-radius:50%;background:#0a84ff;box-shadow:0 0 0 6px rgba(10,132,255,.2);transform:translate(-50%,-50%);pointer-events:none;opacity:.72}
.touchpad-hint{font-size:11px;line-height:1.6;color:#aab8ca;text-align:center;pointer-events:none}
#remote-panel .remote-textbar{margin-top:10px}
</style><body>
<div class="status" id="s">● <a href="/assistant?k=$token" style="color:#66d7e8">Ассист</a></div>
<input class="haptic-switch" id="haptic-switch" type="checkbox" switch aria-hidden="true" tabindex="-1">
<label class="haptic-label" id="haptic-label" for="haptic-switch" aria-hidden="true"></label>
<div class="tabs"><button type="button" class="tab active" id="tab-remote">Пульт</button><button type="button" class="tab" id="tab-apps">Приложения</button><button type="button" class="tab" id="tab-files">Файлы</button><button type="button" class="tab" id="tab-terminal">Терминал</button></div>
<section id="remote-panel">
<div class="remote-brand"><strong>RADIK</strong><span class="connected">● Подключено</span><button type="button" class="extra" onclick="selectTab('terminal')" aria-label="Терминал">⌘</button></div>
<section class="screen-panel">
<div id="screen-toggle" class="off" role="status" aria-hidden="true"></div>
<div class="screen-toolbar" aria-hidden="true">
<button id="zoom-out" type="button">−</button><button id="zoom-reset" type="button">100%</button>
<button id="zoom-in" type="button">+</button><button id="screen-full" type="button">Во весь экран</button>
</div>
<div class="screen-workspace" id="screen-workspace" aria-hidden="true">
<div class="screen-frame" id="screen-frame">
<button id="screen-collapse" class="screen-collapse" type="button">✕</button>
<video id="screen-video" autoplay muted playsinline></video><img id="screen" alt="">
<div class="screen-pointer-layer" id="screen-pointer-layer"><div class="screen-pointer" id="screen-pointer"></div></div>
</div></div>
<div class="touchpad-surface" id="touchpad-surface" role="application" aria-label="Системный тачпад">
  <div class="touchpad-instructions"><strong>RADIK TOUCHPAD</strong><span>Проводи пальцем — курсор двигается на телевизоре</span></div>
  <div class="touchpad-dot" id="touchpad-dot"></div>
  <div class="touchpad-hint">Одно касание · клик&nbsp;&nbsp; Удержание · меню<br>Два пальца · прокрутка · двойное касание · меню<br>Касание, затем повторное касание и движение · перетаскивание</div>
</div>
</section>
<div class="remote-textbar">
<button type="button" id="remote-keyboard" aria-label="Клавиатура iPhone">⌨</button>
<input id="remote-tv-text" type="text" maxlength="512" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" enterkeyhint="send" placeholder="Текст для телевизора…">
<button type="button" id="remote-send" aria-label="Передать текст">➤</button>
</div>
<div id="remote-text-status" role="status">Ввод с iPhone · текст появится в активном поле ТВ</div>
<div class="modebar" aria-label="Режим управления">
<button type="button" id="mode-mouse" class="active">МЫШЬ</button>
<button type="button" id="mode-cinema">КИНО · ЖЕСТЫ</button>
</div>
<div class="mode-status" id="mode-status">● Мышь · вычисления на iPhone</div>
<div class="mode-status" id="compute-status" style="color:#65b9ff">Safari Compute · касания и жесты рассчитываются на iPhone</div>
<div class="mode-status" id="protocol-status">Android TV Remote Protocol · проверка…</div>
<div class="cinema-pad" id="cinema-pad" role="application" aria-label="Жесты управления фильмом">
<div><strong>УПРАВЛЕНИЕ ФИЛЬМОМ</strong><small>Свайп влево / вправо — перемотка</small><small>Двойное касание — пауза / ±10 секунд</small><small>Вертикальный свайп по краям — громкость</small></div>
</div>
<div id="cinema-hint">Автоматический режим включается при обнаружении воспроизведения в поддерживаемом видеоприложении.</div>

<section class="dpad" aria-label="Навигация телевизора">
<span></span><button type="button" aria-label="Вверх" onclick="send('UP')">▲</button><span></span>
<button type="button" aria-label="Влево" onclick="send('LEFT')">◀</button><button class="ok" type="button" onclick="send('OK')">OK</button><button type="button" aria-label="Вправо" onclick="send('RIGHT')">▶</button>
<span></span><button type="button" aria-label="Вниз" onclick="send('DOWN')">▼</button><span></span>
</section>
<div class="controls">
<button class="extra" type="button" onclick="send('BACK')">↶ Назад</button>
<button class="extra" type="button" onclick="send('HOME')">⌂ Домой</button>
<button class="extra" type="button" onclick="send('MENU')">☰ Меню</button>
<button class="volume" type="button" onclick="send('VOL_DOWN')">◀−</button>
<button class="volume" type="button" onclick="send('VOL_UP')">◀+</button>
<button class="extra" type="button" onclick="send('MUTE')">🔇</button>
<button class="extra" type="button" onclick="send('PLAY_PAUSE')">▶Ⅱ</button>
<button class="extra" type="button" onclick="send('SEEK_FORWARD')">▶▶</button>
<button class="power" id="power" type="button" onclick="send('POWER')">⏻ Питание</button>
</div>
</section>
<section id="apps-panel">
<div class="manage-card">
<strong>Приложения телевизора</strong>
<p class="apk-note">Список установленных приложений. Запуск выполняется на телевизоре.</p>
<input id="apps-search" type="search" placeholder="Поиск приложения">
<div class="manage-actions"><button id="apps-filter-all" type="button" class="active">Все</button><button id="apps-filter-favorites" type="button">Избранное</button><button id="apps-refresh" type="button">Обновить список</button></div>
<div class="manage-list" id="apps-list"><div class="apk-note">Загружаю приложения…</div></div>
</div></section>
<section id="files-panel">
<div class="manage-card">
<div class="files-head"><strong>Файлы</strong><span class="files-tag">НА МОЁМ ТВ</span></div>
<p class="apk-note">Яркие категории, крупный фокус и единое окно действий. Изменения разрешены только во внутренней памяти пользователя; удаление выполняется напрямую, без корзины.</p>
<div class="files-toolbar"><input id="files-path" type="text" value="/storage/emulated/0" autocapitalize="off" spellcheck="false" aria-label="Текущий путь"><button id="files-go" type="button">Перейти</button></div>
<div class="files-crumb" id="files-crumb">Внутренняя память · /storage/emulated/0</div>
<div class="manage-actions"><button id="files-up" type="button">↑ Вверх</button><button id="files-new-folder" type="button">＋ Новая папка</button></div>
<div class="manage-actions"><button id="files-upload-button" type="button">↑ Загрузить с iPhone</button><button id="files-sort" type="button">Сортировка: имя ↑</button></div>
<div class="manage-actions files-view-toolbar" aria-label="Вид и оформление файлов">
 <button id="files-theme-toggle" type="button" aria-label="Сменить тему">Тема: авто</button>
 <button id="files-view-list" type="button" aria-pressed="true">☷ Список</button>
 <button id="files-view-grid" type="button" aria-pressed="false">▦ Сетка</button>
</div>
<input id="files-upload-input" type="file" hidden>
<input id="files-search" type="search" placeholder="Поиск в текущей папке" aria-label="Поиск файлов" style="margin-top:8px">
<div class="files-categories" aria-label="Категории файлов">
<button class="files-category active" type="button" data-category="all">Все<span>Все объекты</span></button>
<button class="files-category" type="button" data-category="video">Видео<span>Фильмы и ролики</span></button>
<button class="files-category" type="button" data-category="photo">Фото<span>Изображения</span></button>
<button class="files-category" type="button" data-category="music">Музыка<span>Аудиофайлы</span></button>
<button class="files-category" type="button" data-category="apk">APK<span>Приложения</span></button>
<button class="files-category" type="button" data-category="docs">Документы<span>PDF и офисные</span></button>
<button class="files-category" type="button" data-category="folders">Папки / прочее<span>Остальные файлы</span></button>
</div>
<div class="manage-actions files-selection-toolbar"><button id="files-select-all" type="button">Выбрать всё</button><button id="files-bulk-open" type="button" disabled>Действия · 0</button></div>
<div id="files-operation-status" class="apk-note" role="status"></div>
<progress id="files-transfer-progress" class="files-transfer-progress" max="100" value="0" hidden></progress>
<div id="files-transfer-label" class="files-transfer-label" aria-live="polite"></div>
<div class="files-workspace">
<div class="files-list-pane"><div class="manage-list" id="files-list" aria-label="Содержимое папки"><div class="files-empty">Открой каталог для просмотра.</div></div></div>
<aside class="files-info" id="files-info" aria-live="polite"><div class="files-info-icon">📂</div><h3>Выбери файл или папку</h3><p>Здесь появятся тип, размер и полный путь выбранного объекта.</p></aside>
</div>
<div class="files-picker-backdrop" id="files-picker-backdrop" hidden>
 <div class="files-picker-dialog" role="dialog" aria-modal="true" aria-labelledby="files-picker-title">
  <div class="files-picker-title" id="files-picker-title">Переместить в папку</div>
  <div class="files-picker-path" id="files-picker-path"></div>
  <button type="button" id="files-picker-up">↑ На уровень выше</button>
  <div class="files-picker-list" id="files-picker-list"></div>
  <div class="files-picker-actions"><button type="button" id="files-picker-cancel">Отмена</button><button type="button" class="files-picker-confirm" id="files-picker-confirm">Переместить сюда</button></div>
 </div>
</div>
</div></section>
<section id="terminal-panel">
<div class="manage-card terminal-card">
<h3>Терминал телевизора</h3>
<p>Фоновый терминал работает без открытия окна на телевизоре. Вводи команды здесь — фильм продолжит воспроизводиться. ROOT включай только для команд, которым действительно нужны права суперпользователя.</p>
<pre id="terminal-output">Открой ADB Shell / Терминал на телевизоре. Вывод появится здесь автоматически.</pre>
<div class="terminal-actions">
<button type="button" id="terminal-copy-last">Копировать последний вывод</button>
<button type="button" id="terminal-copy-all">Копировать весь вывод</button>
</div>
<input id="remote-text" type="text" maxlength="4096" autocomplete="off" autocapitalize="off" autocorrect="off" spellcheck="false" enterkeyhint="send" placeholder="Введи команду…">
<label class="terminal-root-toggle"><input id="terminal-root" type="checkbox"> Выполнять от ROOT (подтверждать каждый запуск)</label>
<button type="button" id="terminal-run">Выполнить команду</button>
<button type="button" id="terminal-clear-history" style="width:100%;min-height:46px;background:#8b3030">СТЕРЕТЬ ИСТОРИЮ КОМАНД</button>
<div id="terminal-bridge-status">Фоновый терминал готов · окно на ТВ не требуется</div>
<div id="terminal-copy-status" role="status">Кнопки копирования доступны в Safari на iPhone.</div>
<textarea id="terminal-copy-buffer" readonly aria-label="Текст для ручного копирования"></textarea>
</div>
</section>
<script>
const params=new URLSearchParams(location.search);
const token=params.get('k');
const initialTab=params.get('tab');
const status=document.getElementById('s');
const screen=document.getElementById('screen');
const screenVideo=document.getElementById('screen-video');
const screenFrame=document.getElementById('screen-frame');
const screenToggle=document.getElementById('screen-toggle');
const powerButton=document.getElementById('power');
const zoomOut=document.getElementById('zoom-out');
const zoomIn=document.getElementById('zoom-in');
const zoomReset=document.getElementById('zoom-reset');
const screenFull=document.getElementById('screen-full');
const screenCollapse=document.getElementById('screen-collapse');
let screenActive=false,tvSleeping=false,powerBusy=false,screenPermissionReady=false;
let videoPeer=null,videoStarting=false,videoRetries=0,reconnectTimer=null;
function scheduleVideoReconnect(delay){
 if(!screenActive||!screenPermissionReady||reconnectTimer!==null)return;
 reconnectTimer=setTimeout(()=>{
  reconnectTimer=null;
  if(screenActive&&screenPermissionReady&&!videoPeer&&!videoStarting)startVideoStream();
 },delay);
}
let zoom=1,panX=0,panY=0;
function lockControls(locked){
 document.querySelectorAll('button[onclick]').forEach(b=>{if(b!==powerButton)b.disabled=locked;});
}
function hapticTick(){
 try{
  const toggle=document.getElementById('haptic-switch');
  const label=document.getElementById('haptic-label');
  if(!toggle||!label)return;
  toggle.checked=!toggle.checked;
  label.click();
 }catch(e){}
}
async function sendNow(command){
 if(powerBusy || (tvSleeping && command!=='POWER'))return;
 hapticTick();
 const isPower=command==='POWER';
 const controller=new AbortController();
 let timeout=null;
 if(isPower){powerBusy=true;powerButton.disabled=true;}
 const requestStartedAt=performance.now();
 try{
  if(isPower)timeout=setTimeout(()=>controller.abort(),8000);
  const r=await fetch('/cmd?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({command}),signal:controller.signal,cache:'no-store'
  });
  const j=await r.json();
  const roundTripMs=Math.round(performance.now()-requestStartedAt);
  status.dataset.remoteLatency=String(roundTripMs);
  status.title='Ответ ТВ: '+(Number.isFinite(j.serverMs)?j.serverMs:'—')+' мс · полный запрос: '+roundTripMs+' мс';
  if(!isPower && j.ok)status.textContent='● Команда передана · '+roundTripMs+' мс';
  if(isPower && !j.stale && typeof j.sleeping==='boolean'){
   tvSleeping=j.sleeping;
   lockControls(tvSleeping);
  }
  if(isPower){
   if(j.ok)status.textContent=tvSleeping?'● Экран погашен · ТВ в сети':'● Пульт подключён';
   else status.textContent=j.stale?'Команда устарела · нажми ещё раз':'Не удалось изменить режим экрана';
  }
  return !!j.ok;
 }catch(e){
  if(isPower){tvSleeping=false;lockControls(false);status.textContent='Нет ответа от ТВ · можно повторить питание';}
  else status.textContent='Нет связи';
  return false;
 }finally{
  if(timeout!==null)clearTimeout(timeout);
  if(isPower){powerBusy=false;powerButton.disabled=false;}
 }
}
// Direct path: iPhone -> local TV server -> persistent Android input injector.
function send(command){return sendNow(command);}
const mouseModeButton=document.getElementById('mode-mouse');
const cinemaModeButton=document.getElementById('mode-cinema');
const modeStatus=document.getElementById('mode-status');
const cinemaPad=document.getElementById('cinema-pad');
const screenPointerLayer=document.getElementById('screen-pointer-layer');
const screenPointer=document.getElementById('screen-pointer');
let controlMode='mouse',manualMode=false,autoPlayingCount=0;
let pointerX=960,pointerY=540,displayWidth=1920,displayHeight=1080,displaySizeConfirmed=false;
let touchStart=null,dragging=false,holdTimer=null;
let pendingClickTimer=null,pendingClickAt=0,pendingClickX=0,pendingClickY=0,doubleTapCandidate=false;
let lastTapAt=0,lastTapX=0,lastTapY=0; // cinema-mode double-tap gesture state
let screenLastTapAt=0,screenLastTapX=0,screenLastTapY=0;
let screenPointers=new Map(),screenScrolling=false,screenScrollAxis=null,lastScreenScrollX=0,lastScreenScrollY=0,lastScreenScrollAt=0;
let screenMoveTimer=null,pendingScreenMove=null;
let stateTimer=null,stateBusy=false;
const STATE_POLL_INTERVAL_MS=8000; // TV MediaSession inspection is deliberately infrequent; input logic stays on iPhone.
function setControlMode(mode,manual){
 controlMode=mode;
 if(manual){manualMode=true;stopStatePolling();}
 mouseModeButton.classList.toggle('active',mode==='mouse');
 cinemaModeButton.classList.toggle('active',mode==='cinema');
 cinemaPad.style.display=mode==='cinema'?'flex':'none';
 modeStatus.textContent=mode==='mouse'?'● Курсор на изображении ТВ · касайся экрана':'● Кино · жесты обрабатывает iPhone';
 modeStatus.style.color=mode==='mouse'?'#65b9ff':'#55d8c8';
}
mouseModeButton.addEventListener('click',()=>{
 if(controlMode==='mouse'&&manualMode){manualMode=false;modeStatus.textContent='● Автоматическое переключение включено';startStatePolling();}
 else setControlMode('mouse',true);
});
cinemaModeButton.addEventListener('click',()=>{
 if(controlMode==='cinema'&&manualMode){manualMode=false;modeStatus.textContent='● Автоматическое переключение включено';startStatePolling();}
 else setControlMode('cinema',true);
});
async function sendPointerRequest(action,x,y){
 const started=performance.now();
 try{
  const response=await fetch('/pointer?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({action,x:Math.round(x),y:Math.round(y)}),cache:'no-store'
  });
  const result=await response.json();
  const elapsed=Math.round(performance.now()-started);
  status.dataset.pointerLatency=String(elapsed);
  if(!result.ok){status.textContent='Указатель ТВ: '+(result.error||'событие отклонено');return false;}
  status.textContent='● Пульт подключён · '+elapsed+' мс';
  return true;
 }catch(e){status.textContent='Нет связи с телевизором';return false;}
}
let pointerMovePending=null,pointerMovePump=null,pointerCommandQueue=Promise.resolve();
function enqueuePointerCommand(action,x,y){
 const run=()=>sendPointerRequest(action,x,y);
 const task=pointerCommandQueue.then(run,run);
 pointerCommandQueue=task.catch(()=>false);
 return task;
}
function sendPointer(action,x,y){
 if(action==='move'){
  pointerMovePending={x,y};
  if(!pointerMovePump){
   pointerMovePump=(async()=>{
    while(pointerMovePending){
     const point=pointerMovePending;pointerMovePending=null;
     await enqueuePointerCommand('move',point.x,point.y);
    }
   })().finally(()=>{pointerMovePump=null;});
  }
  return pointerMovePump;
 }
 return (async()=>{
  if(pointerMovePump)await pointerMovePump;
  return enqueuePointerCommand(action,x,y);
 })();
}
const touchpadSurface=document.getElementById('touchpad-surface');
const touchpadDot=document.getElementById('touchpad-dot');
const padPoints=new Map();
let padPrimary=null,padLastX=0,padLastY=0,padStartX=0,padStartY=0,padMoved=false,padDragging=false,padHoldTimer=null,padHoldFired=false;
let padScrollRemainder=0,padLastScrollAt=0,padLastScrollAction='',padLastTapAt=0,padLastTapX=0,padLastTapY=0;
let padLastMoveAt=0,padSmoothSpeed=0,padTwoDownAt=0,padTwoTravel=0,padTwoLastX=0,padTwoLastY=0,padDragArmed=false;
function clampPointer(){
 pointerX=Math.max(0,Math.min(displayWidth-1,pointerX));
 pointerY=Math.max(0,Math.min(displayHeight-1,pointerY));
}
function updateTouchpadDot(x,y){
 if(!touchpadDot||!touchpadSurface)return;
 const rect=touchpadSurface.getBoundingClientRect();
 touchpadDot.style.left=(x-rect.left)+'px';
 touchpadDot.style.top=(y-rect.top)+'px';
}
touchpadSurface.addEventListener('pointerdown',event=>{
 event.preventDefault();
 try{touchpadSurface.setPointerCapture(event.pointerId);}catch(e){}
 padPoints.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(padPoints.size===1){
  padPrimary=event.pointerId;padLastX=event.clientX;padLastY=event.clientY;padMoved=false;
  padStartX=event.clientX;padStartY=event.clientY;padHoldFired=false;padLastMoveAt=event.timeStamp||performance.now();padSmoothSpeed=0;
  padDragArmed=Date.now()-padLastTapAt<300&&Math.hypot(event.clientX-padLastTapX,event.clientY-padLastTapY)<60;
  padHoldTimer=setTimeout(()=>{
   if(padPrimary!==null&&padPoints.size===1&&!padMoved&&!padDragging){
    padDragArmed=false;padHoldFired=true;sendPointer('menu',pointerX,pointerY);
    status.textContent='● Меню';
   }
  },650);
 }else{
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  if(padDragging){sendPointer('up',pointerX,pointerY);padDragging=false;}
  padMoved=true;padPrimary=null;padScrollRemainder=0;
  const two=Array.from(padPoints.values()).slice(0,2);
  padTwoDownAt=Date.now();padTwoTravel=0;padTwoLastX=(two[0].x+two[1].x)/2;padTwoLastY=(two[0].y+two[1].y)/2;
 }
 updateTouchpadDot(event.clientX,event.clientY);
});
touchpadSurface.addEventListener('pointermove',event=>{
 if(!padPoints.has(event.pointerId))return;
 event.preventDefault();
 const previous=padPoints.get(event.pointerId);
 padPoints.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(padPoints.size>=2){
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  const points=Array.from(padPoints.values()).slice(0,2);
  const centerX=(points[0].x+points[1].x)/2,centerY=(points[0].y+points[1].y)/2;
  const deltaX=centerX-padTwoLastX,delta=centerY-padTwoLastY;
  padTwoTravel+=Math.hypot(deltaX,delta);padTwoLastX=centerX;padTwoLastY=centerY;padLastY=centerY;
  padScrollRemainder+=delta;
  while(padScrollRemainder<=-24){sendPointer('scrollUp',pointerX,pointerY);padLastScrollAction='scrollUp';padLastScrollAt=Date.now();padScrollRemainder+=24;}
  while(padScrollRemainder>=24){sendPointer('scrollDown',pointerX,pointerY);padLastScrollAction='scrollDown';padLastScrollAt=Date.now();padScrollRemainder-=24;}
  updateTouchpadDot(event.clientX,event.clientY);
  return;
 }
 if(padPrimary!==event.pointerId)return;
 const dx=event.clientX-previous.x,dy=event.clientY-previous.y;
 if(Math.abs(event.clientX-padStartX)+Math.abs(event.clientY-padStartY)>3){
  padMoved=true;
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  const now=event.timeStamp||performance.now(),dt=Math.max(1,now-padLastMoveAt);
  const speed=Math.hypot(dx,dy)/dt;
  padSmoothSpeed=padSmoothSpeed===0?speed:padSmoothSpeed*0.5+speed*0.5;
  const t=Math.max(0,Math.min(1,(padSmoothSpeed-0.04)/1.36));
  const acceleration=1.6+4.6*t*t*(3-2*t);
  if(padDragArmed&&!padDragging){padDragging=true;padDragArmed=false;sendPointer('down',pointerX,pointerY);}
  pointerX+=dx*acceleration;pointerY+=dy*acceleration;clampPointer();
  sendPointer('move',pointerX,pointerY);
  padLastMoveAt=now;
 }
 padLastX=event.clientX;padLastY=event.clientY;
 updateTouchpadDot(event.clientX,event.clientY);
});
async function finishTouchpadPointer(event){
 if(!padPoints.has(event.pointerId))return;
 padPoints.delete(event.pointerId);
 if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
 if(padDragging&&padPoints.size===0){
  await sendPointer('up',pointerX,pointerY);padDragging=false;
 }else if(padPrimary===event.pointerId&&padPoints.size===0&&!padMoved&&!padHoldFired){
  const now=Date.now();
  await sendPointer('click',pointerX,pointerY);
  padLastTapAt=now;padLastTapX=event.clientX;padLastTapY=event.clientY;
 }
 if(padPoints.size===0){
  if(padTwoDownAt>0&&Date.now()-padTwoDownAt<320&&padTwoTravel<18&&!padDragging){
   await sendPointer('menu',pointerX,pointerY);
  }
  padTwoDownAt=0;padTwoTravel=0;padPrimary=null;padMoved=false;padDragArmed=false;padScrollRemainder=0;
  // A short inertial tail keeps scrolling responsive without leaving a long command queue.
  if(padLastScrollAction&&Date.now()-padLastScrollAt<110){
   const action=padLastScrollAction,delay=70;
   setTimeout(()=>sendPointer(action,pointerX,pointerY),delay);
   setTimeout(()=>sendPointer(action,pointerX,pointerY),delay*2);
  }
  padLastScrollAction='';
 }
}
touchpadSurface.addEventListener('pointerup',finishTouchpadPointer);
touchpadSurface.addEventListener('pointercancel',async event=>{
 if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
 if(padDragging)await sendPointer('up',pointerX,pointerY);
 padDragging=false;padPoints.clear();padPrimary=null;padMoved=false;padScrollRemainder=0;
});
touchpadSurface.addEventListener('contextmenu',event=>event.preventDefault());

let pointerMoveTimer=null,pendingPointerMove=null;
function queuePointerMove(){
 pendingPointerMove={x:pointerX,y:pointerY};
 if(pointerMoveTimer!==null)return;
 pointerMoveTimer=setTimeout(async()=>{
  pointerMoveTimer=null;
  const point=pendingPointerMove;pendingPointerMove=null;
  if(point&&controlMode==='mouse')await sendPointer('move',point.x,point.y);
 },8);
}
async function flushPointerMove(){
 if(pointerMoveTimer!==null){clearTimeout(pointerMoveTimer);pointerMoveTimer=null;}
 const point=pendingPointerMove;pendingPointerMove=null;
 if(point&&controlMode==='mouse')await sendPointer('move',point.x,point.y);
}
function updateScreenPointer(){
 const nw=(screenVideo.videoWidth||screen.naturalWidth),nh=(screenVideo.videoHeight||screen.naturalHeight),fw=screenFrame.clientWidth,fh=screenFrame.clientHeight;
 if(!nw||!nh||!fw||!fh)return;
 const fit=Math.min(fw/nw,fh/nh),imageW=nw*fit,imageH=nh*fit;
 const left=(fw-imageW)/2+pointerX*fit,top=(fh-imageH)/2+pointerY*fit;
 screenPointer.style.left=left+'px';
 screenPointer.style.top=top+'px';
 screenPointer.style.display='block';
 screenPointerLayer.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
}
function averageScreenPosition(){
 const points=Array.from(screenPointers.values());
 return {x:points.reduce((sum,p)=>sum+p.x,0)/points.length,y:points.reduce((sum,p)=>sum+p.y,0)/points.length};
}
function cancelPendingSingleClick(){
 if(pendingClickTimer!==null){clearTimeout(pendingClickTimer);pendingClickTimer=null;}
}
function screenPointToDisplay(point){
 if(!displaySizeConfirmed||!point||!(screenVideo.videoWidth||screen.naturalWidth)||!(screenVideo.videoHeight||screen.naturalHeight))return null;
 return {
  x:Math.max(0,Math.min(displayWidth-1,Math.round(point.x*displayWidth/(screenVideo.videoWidth||screen.naturalWidth)))),
  y:Math.max(0,Math.min(displayHeight-1,Math.round(point.y*displayHeight/(screenVideo.videoHeight||screen.naturalHeight))))
 };
}
function moveScreenPointer(clientX,clientY){
 const point=sourcePoint(clientX,clientY),mapped=screenPointToDisplay(point);
 if(!mapped)return false;
 pointerX=Math.max(0,Math.min(displayWidth-1,mapped.x));
 pointerY=Math.max(0,Math.min(displayHeight-1,mapped.y));
 updateScreenPointer();
 return true;
}
function queueScreenPointerMove(){
 pendingScreenMove={x:pointerX,y:pointerY};
 if(screenMoveTimer!==null)return;
 screenMoveTimer=setTimeout(()=>{
  screenMoveTimer=null;
  const point=pendingScreenMove;pendingScreenMove=null;
  if(point)sendPointer('move',point.x,point.y);
 },8);
}
async function flushScreenPointerMove(){
 if(screenMoveTimer!==null){clearTimeout(screenMoveTimer);screenMoveTimer=null;}
 const point=pendingScreenMove;pendingScreenMove=null;
 if(point)await sendPointer('move',point.x,point.y);
}
function queueScreenSingleClick(){
 if(zoom<=1.001){
  screenLastTapAt=Date.now();screenLastTapX=touchStart?.x??screenLastTapX;screenLastTapY=touchStart?.y??screenLastTapY;
  sendPointer('click',pointerX,pointerY);
  return;
 }
 cancelPendingSingleClick();
 pendingClickAt=Date.now();pendingClickX=touchStart?.x??pendingClickX;pendingClickY=touchStart?.y??pendingClickY;
 pendingClickTimer=setTimeout(()=>{pendingClickTimer=null;sendPointer('click',pointerX,pointerY);},260);
}
async function sendScreenDoubleClick(){
 cancelPendingSingleClick();screenLastTapAt=0;
 // The first tap was already sent immediately; this is the second click.
 await sendPointer('click',pointerX,pointerY);
}
let pinchStartDistance=0,pinchStartZoom=1,pinchStartCenter={x:0,y:0},pinchStartPan={x:0,y:0},panGesture=false;
let twoFingerMode='undecided',twoFingerScrollRemainder=0,twoFingerLastCenterY=0;
function pointerDistance(a,b){return Math.hypot(a.x-b.x,a.y-b.y);}
function pointerCenter(a,b){return {x:(a.x+b.x)/2,y:(a.y+b.y)/2};}
function beginPinch(){
 const pts=Array.from(screenPointers.values()).slice(0,2);if(pts.length<2)return;
 if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 if(dragging)sendPointer('up',pointerX,pointerY);
 cancelPendingSingleClick();screenLastTapAt=0;touchStart=null;dragging=false;doubleTapCandidate=false;screenScrolling=true;
 pinchStartDistance=Math.max(1,pointerDistance(pts[0],pts[1]));
 pinchStartZoom=zoom;pinchStartCenter=pointerCenter(pts[0],pts[1]);pinchStartPan={x:panX,y:panY};
 twoFingerMode='undecided';twoFingerScrollRemainder=0;twoFingerLastCenterY=pinchStartCenter.y;
}
screenFrame.addEventListener('pointerdown',event=>{
 if(controlMode!=='mouse'||!screenActive||event.target===screenCollapse)return;
 if(!displaySizeConfirmed){status.textContent='Синхронизирую разрешение экрана ТВ…';return;}
 event.preventDefault();try{screenFrame.setPointerCapture(event.pointerId);}catch(e){}
 screenPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(screenPointers.size>=2){beginPinch();return;}
 if(zoom>1.001){
  const resetTap=pendingClickTimer!==null&&Date.now()-pendingClickAt<=280&&Math.hypot(event.clientX-pendingClickX,event.clientY-pendingClickY)<=44;
  doubleTapCandidate=resetTap;if(resetTap)cancelPendingSingleClick();
  // Capture the tapped image coordinate before any pan gesture. Without this,
  // a tap at non-100% zoom reused the previous pointer position.
  moveScreenPointer(event.clientX,event.clientY);
  panGesture=true;touchStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY,moved:false};return;
 }
 panGesture=false;
 const canDoubleTap=screenLastTapAt>0&&Date.now()-screenLastTapAt<=280&&Math.hypot(event.clientX-screenLastTapX,event.clientY-screenLastTapY)<=44;
 doubleTapCandidate=canDoubleTap;if(canDoubleTap)screenLastTapAt=0;
 moveScreenPointer(event.clientX,event.clientY);
 touchStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY,moved:false};dragging=false;
 holdTimer=setTimeout(()=>{if(touchStart&&!touchStart.moved&&!panGesture){if(doubleTapCandidate){doubleTapCandidate=false;sendPointer('click',pointerX,pointerY);}dragging=true;sendPointer('down',pointerX,pointerY);}},420);
});
screenFrame.addEventListener('pointermove',event=>{
 if(!screenPointers.has(event.pointerId)||controlMode!=='mouse')return;
 screenPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(screenPointers.size>=2&&screenScrolling){
  const pts=Array.from(screenPointers.values()).slice(0,2),center=pointerCenter(pts[0],pts[1]);
  const distance=Math.max(1,pointerDistance(pts[0],pts[1]));
  const centerDx=center.x-pinchStartCenter.x,centerDy=center.y-pinchStartCenter.y;
  const distanceDelta=Math.abs(distance-pinchStartDistance);
  if(twoFingerMode==='undecided'){
   if(Math.abs(centerDy)>18&&Math.abs(centerDy)>Math.abs(centerDx)*1.2&&Math.abs(centerDy)>distanceDelta*1.25)twoFingerMode='scroll';
   else if(distanceDelta>10)twoFingerMode='zoom';
   else if(Math.abs(centerDx)>18&&Math.abs(centerDx)>Math.abs(centerDy)*1.2)twoFingerMode='pan';
  }
  if(twoFingerMode==='scroll'){
   const step=center.y-twoFingerLastCenterY;
   twoFingerScrollRemainder+=step;
   twoFingerLastCenterY=center.y;
   while(twoFingerScrollRemainder<=-42){sendPointer('scrollUp',pointerX,pointerY);twoFingerScrollRemainder+=42;}
   while(twoFingerScrollRemainder>=42){sendPointer('scrollDown',pointerX,pointerY);twoFingerScrollRemainder-=42;}
  }else if(twoFingerMode==='zoom'){
   zoom=Math.max(1,Math.min(4,pinchStartZoom*distance/pinchStartDistance));
   panX=pinchStartPan.x+(center.x-pinchStartCenter.x);panY=pinchStartPan.y+(center.y-pinchStartCenter.y);applyZoom();
  }else if(twoFingerMode==='pan'){
   panX=pinchStartPan.x+centerDx;panY=pinchStartPan.y+centerDy;applyZoom();
  }
  return;
 }
 if(!touchStart)return;
 const dx=event.clientX-touchStart.lastX,dy=event.clientY-touchStart.lastY;
 if(Math.abs(event.clientX-touchStart.x)+Math.abs(event.clientY-touchStart.y)>5){
  touchStart.moved=true;
  if(panGesture){doubleTapCandidate=false;panX+=dx;panY+=dy;applyZoom();}
  else{
   if(doubleTapCandidate){doubleTapCandidate=false;sendPointer('click',pointerX,pointerY);}
   if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
   moveScreenPointer(event.clientX,event.clientY);queueScreenPointerMove();
  }
 }
 touchStart.lastX=event.clientX;touchStart.lastY=event.clientY;
});
async function finishScreenPointer(event){
 screenPointers.delete(event.pointerId);
 if(screenScrolling){if(screenPointers.size<2){screenScrolling=false;screenScrollAxis=null;panGesture=false;touchStart=null;twoFingerMode='undecided';twoFingerScrollRemainder=0;}return;}
 if(!touchStart)return;
 if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 if(panGesture){
  if(!touchStart.moved){
   if(doubleTapCandidate){doubleTapCandidate=false;setZoom(1);}
   else{queueScreenSingleClick();}
  }
 }else{
  moveScreenPointer(event.clientX,event.clientY);
  await flushScreenPointerMove();
  if(dragging)await sendPointer('up',pointerX,pointerY);
  else if(!touchStart.moved){if(doubleTapCandidate){doubleTapCandidate=false;await sendScreenDoubleClick();}else queueScreenSingleClick();}
 }
 touchStart=null;dragging=false;panGesture=false;
}
screenFrame.addEventListener('pointerup',finishScreenPointer);
screenFrame.addEventListener('pointercancel',async event=>{
 screenPointers.delete(event.pointerId);if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 cancelPendingSingleClick();screenLastTapAt=0;doubleTapCandidate=false;
 if(dragging){await flushScreenPointerMove();await sendPointer('up',pointerX,pointerY);}
 touchStart=null;dragging=false;screenScrolling=false;screenScrollAxis=null;panGesture=false;twoFingerMode='undecided';twoFingerScrollRemainder=0;screenPointers.clear();
});
async function sendCinemaGesture(command){
 if(controlMode!=='cinema')return;
 await send(command);
}
cinemaPad.addEventListener('pointerdown',event=>{
 if(controlMode!=='cinema')return;
 event.preventDefault();cinemaPad.setPointerCapture(event.pointerId);
 touchStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY,time:Date.now(),moved:false};
});
cinemaPad.addEventListener('pointerup',event=>{
 if(!touchStart)return;
 const dx=event.clientX-touchStart.x,dy=event.clientY-touchStart.y;
 const elapsed=Date.now()-touchStart.time;
 const rect=cinemaPad.getBoundingClientRect();
 const relativeX=(touchStart.x-rect.left)/rect.width;
 if(Math.abs(dx)>45&&Math.abs(dx)>Math.abs(dy)*1.25){
  sendCinemaGesture(dx<0?'SEEK_FORWARD':'SEEK_BACK');
 }else if(Math.abs(dy)>45&&Math.abs(dy)>Math.abs(dx)*1.25){
  if(relativeX>0.62)sendCinemaGesture(dy<0?'VOL_UP':'VOL_DOWN');
  else if(relativeX<0.38)status.textContent='Яркость ТВ не поддерживается универсальным жестом';
 }else{
  const now=Date.now();
  if(now-lastTapAt<330&&Math.abs(event.clientX-lastTapX)<45&&Math.abs(event.clientY-lastTapY)<45){
   if(relativeX<0.33)sendCinemaGesture('SEEK_BACK');
   else if(relativeX>0.67)sendCinemaGesture('SEEK_FORWARD');
   else sendCinemaGesture('PLAY_PAUSE');
   lastTapAt=0;
  }else{lastTapAt=now;lastTapX=event.clientX;lastTapY=event.clientY;}
 }
 touchStart=null;
});
cinemaPad.addEventListener('pointercancel',()=>{touchStart=null;});
function stopStatePolling(){if(stateTimer!==null){clearInterval(stateTimer);stateTimer=null;}}
function startStatePolling(){stopStatePolling();if(manualMode)return;pollRemoteState();stateTimer=setInterval(pollRemoteState,STATE_POLL_INTERVAL_MS);}
async function pollRemoteState(){
 if(manualMode||stateBusy||document.visibilityState==='hidden')return;
 stateBusy=true;
 try{
  const response=await fetch('/state?k='+encodeURIComponent(token)+'&t='+Date.now(),{cache:'no-store'});
  if(!response.ok)throw new Error('state');
  const data=await response.json();
  if(Number(data.width)>0&&Number(data.height)>0){
   displayWidth=Number(data.width);displayHeight=Number(data.height);displaySizeConfirmed=true;
  }
  if(!pointerDot.style.display)updatePointerDot();
  if(data.autoCinema){autoPlayingCount=Math.min(3,autoPlayingCount+1);}else{autoPlayingCount=Math.max(0,autoPlayingCount-1);}
  // Keep the universal touchpad active in every foreground app; never switch to cinema mode automatically.
  if(data.foregroundPackage)document.getElementById('cinema-hint').textContent='Активно: '+data.foregroundPackage+(data.autoCinema?' · воспроизведение обнаружено':' · ожидание видео');
 }catch(e){
  document.getElementById('cinema-hint').textContent='Автоопределение недоступно · режимы можно переключать вручную';
 }finally{stateBusy=false;}
}
startStatePolling();
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible'){startStatePolling();checkConnection();}else{stopStatePolling();}});
function applyZoom(){
 zoom=Math.max(1,Math.min(4,zoom));
 if(zoom===1){panX=0;panY=0;}
 const maxX=screenFrame.clientWidth*(zoom-1)/2;
 const maxY=screenFrame.clientHeight*(zoom-1)/2;
 panX=Math.max(-maxX,Math.min(maxX,panX));
 panY=Math.max(-maxY,Math.min(maxY,panY));
 screen.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
 screenVideo.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
 screenPointerLayer.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
 zoomReset.textContent=Math.round(zoom*100)+'%';
}
function setZoom(next){zoom=next;applyZoom();}
zoomIn.addEventListener('click',()=>setZoom(zoom+0.25));
zoomOut.addEventListener('click',()=>setZoom(zoom-0.25));
zoomReset.addEventListener('click',()=>setZoom(1));
function collapseScreen(){screenFrame.classList.remove('expanded');screenFull.textContent='Во весь экран';screenFull.setAttribute('aria-pressed','false');screenCollapse.style.display='none';}
screenFull.addEventListener('click',()=>{
 const expanded=screenFrame.classList.toggle('expanded');
 screenFull.textContent=expanded?'Свернуть':'Во весь экран';
 screenFull.setAttribute('aria-pressed',String(expanded));
 screenCollapse.style.display=expanded?'flex':'none';
});
document.addEventListener('keydown',event=>{if(event.key==='Escape'&&screenFrame.classList.contains('expanded')){event.preventDefault();collapseScreen();}});
screenCollapse.addEventListener('pointerdown',event=>event.stopPropagation());
screenCollapse.addEventListener('click',event=>{event.stopPropagation();collapseScreen();});
const remoteTvText=document.getElementById('remote-tv-text');
const remoteTextStatus=document.getElementById('remote-text-status');
const remoteKeyboardButton=document.getElementById('remote-keyboard');
const remoteSendButton=document.getElementById('remote-send');
let remoteTextTimer=null,remoteTextLastSent='';
async function postRemoteTvText(finish=false){
 if(!remoteTvText)return;
 const value=remoteTvText.value;
 try{
  const response=await fetch('/keyboard/text?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({text:value,finish})
  });
  const result=await response.json();
  if(!response.ok||!result.ok)throw new Error(result.message||'Клавиатура недоступна');
  remoteTextStatus.textContent=finish?'✓ Текст передан на ТВ':'● Ввод передаётся на ТВ';
  remoteTextLastSent=value;
  if(finish)remoteTvText.value='';
 }catch(error){remoteTextStatus.textContent=error.message||'Не удалось передать текст';}
}
remoteTvText.addEventListener('input',()=>{
 if(remoteTextTimer!==null)clearTimeout(remoteTextTimer);
 remoteTextTimer=setTimeout(()=>postRemoteTvText(false),90);
});
remoteTvText.addEventListener('keydown',event=>{
 if(event.key==='Enter'){event.preventDefault();if(remoteTextTimer!==null)clearTimeout(remoteTextTimer);postRemoteTvText(true);}
});
remoteSendButton.addEventListener('click',()=>{if(remoteTextTimer!==null)clearTimeout(remoteTextTimer);postRemoteTvText(true);});
remoteKeyboardButton.addEventListener('click',()=>remoteTvText.focus());
const terminalInput=document.getElementById('remote-text');
const terminalOutput=document.getElementById('terminal-output');
const terminalBridgeStatus=document.getElementById('terminal-bridge-status');
let terminalInputTimer=null,terminalPollTimer=null,terminalPollBusy=false,lastTerminalOutput='',lastTerminalOutputRevision=-1;
const terminalCopyStatus=document.getElementById('terminal-copy-status');
const terminalCopyBuffer=document.getElementById('terminal-copy-buffer');
function getLastTerminalBlock(value){
 const rootStart=value.lastIndexOf('\nroot@');
 const shellStart=value.lastIndexOf('\nshell@');
 const start=Math.max(rootStart,shellStart);
 return (start>=0?value.slice(start+1):value).trim();
}
function showManualCopy(value){
 terminalCopyBuffer.value=value;
 terminalCopyBuffer.style.display='block';
 terminalCopyBuffer.focus();terminalCopyBuffer.select();terminalCopyBuffer.setSelectionRange(0,value.length);
 terminalCopyStatus.textContent='Safari не разрешил автоматическое копирование. Удерживай выделенный текст и нажми «Копировать».';
}
function copyTextToIPhone(value){
 const text=value||'';
 if(!text){terminalCopyStatus.textContent='Пока нечего копировать: терминал не прислал вывод.';return;}
 let copied=false;
 const helper=document.createElement('textarea');
 helper.value=text;helper.setAttribute('readonly','');
 helper.style.position='fixed';helper.style.left='-9999px';helper.style.top='0';
 document.body.appendChild(helper);
 helper.focus();helper.select();helper.setSelectionRange(0,helper.value.length);
 try{copied=document.execCommand('copy');}catch(error){copied=false;}
 helper.remove();
 if(copied){
  terminalCopyBuffer.style.display='none';
  terminalCopyStatus.textContent='✓ Текст скопирован в буфер обмена iPhone. Теперь вставь его в чат.';
  return;
 }
 if(navigator.clipboard&&navigator.clipboard.writeText){
  navigator.clipboard.writeText(text).then(()=>{
   terminalCopyBuffer.style.display='none';
   terminalCopyStatus.textContent='✓ Текст скопирован в буфер обмена iPhone. Теперь вставь его в чат.';
  }).catch(()=>showManualCopy(text));
 }else showManualCopy(text);
}
document.getElementById('terminal-copy-last').addEventListener('click',()=>copyTextToIPhone(getLastTerminalBlock(lastTerminalOutput)));
document.getElementById('terminal-copy-all').addEventListener('click',()=>copyTextToIPhone(lastTerminalOutput));

async function postTerminalCommand(){
 const command=terminalInput.value.trim();
 if(!command)return;
 const root=document.getElementById('terminal-root').checked;
 const risky=/\b(rm|reboot|shutdown|poweroff|dd|flash|erase|wipe|format|mkfs|mount|umount|setprop|kill|killall|chmod|chown)\b|pm\s+(disable|uninstall|clear)|settings\s+put|svc\s+power|\/dev\/block|of=\/dev\//i.test(command);
 const confirmed=(root||risky)?window.confirm((root?'ROOT включён. ':'')+'Команда может изменить систему или данные. Выполнить её?\\n\\n'+command):false;
 if((root||risky)&&!confirmed){terminalBridgeStatus.textContent='Команда отменена';return;}
 try{
  terminalBridgeStatus.textContent='Отправка команды…';
  const response=await fetch('/terminal/exec?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({command,root,confirmed})
  });
  const result=await response.json();
  if(!response.ok||!result.ok)throw new Error(result.message||'Не удалось запустить');
  terminalInput.value='';
  terminalBridgeStatus.textContent='✓ Команда выполняется в фоне. Просмотр фильма не прерывается.';
  pollTerminalBridge();
 }catch(error){terminalBridgeStatus.textContent=error.message||'Ошибка фонового терминала';}
}
document.getElementById('terminal-run').addEventListener('click',postTerminalCommand);
document.getElementById('terminal-clear-history').addEventListener('click',async()=>{
 if(!window.confirm('Начать новую сессию терминала? Старая история команд и старый вывод будут очищены из текущего просмотра и копирования. Файлы и настройки не затрагиваются.'))return;
 const button=document.getElementById('terminal-clear-history');
 button.disabled=true;
 try{
  const response=await fetch('/terminal/history/clear?k='+encodeURIComponent(token),{method:'POST'});
  const result=await response.json();
  if(!response.ok||!result.ok)throw new Error(result.message||'Не удалось очистить историю');
  lastTerminalOutput='';
  lastTerminalOutputRevision=-1;
  terminalOutput.textContent='Новая сессия терминала. Введи команду…';
  terminalCopyStatus.textContent='Вывод новой сессии будет доступен для копирования.';
  terminalBridgeStatus.textContent='✓ Новая сессия начата. Старый вывод больше не попадёт в копирование.';
  pollTerminalBridge();
 }catch(error){terminalBridgeStatus.textContent=error.message||'Ошибка очистки истории';}
 finally{button.disabled=false;}
});
terminalInput.addEventListener('keydown',event=>{
 if(event.key==='Enter'){event.preventDefault();postTerminalCommand();}
});
async function pollTerminalBridge(){
 if(terminalPollBusy||document.visibilityState==='hidden')return;
 terminalPollBusy=true;
 try{
  const response=await fetch('/terminal/state?k='+encodeURIComponent(token)+'&outRev='+lastTerminalOutputRevision+'&t='+Date.now(),{cache:'no-store'});
  if(!response.ok)throw new Error('terminal');
  const data=await response.json();
  if(typeof data.output==='string'){
   lastTerminalOutput=data.output;
   lastTerminalOutputRevision=Number(data.outputRevision||0);
   terminalOutput.textContent=lastTerminalOutput||'Фоновый терминал готов. Введи команду с iPhone — окно на ТВ не требуется.';
   terminalOutput.scrollTop=terminalOutput.scrollHeight;
  }
  if(document.activeElement!==terminalInput&&terminalInput.value!==(data.input||'')){
   terminalInput.value=data.input||'';
  }
  terminalBridgeStatus.textContent=data.running
   ?'● Команда выполняется в фоне на телевизоре'
   :'● Фоновый терминал готов · можно отправлять команды во время фильма';
 }catch(error){terminalBridgeStatus.textContent='Ожидание связи с терминалом ТВ';}
 finally{terminalPollBusy=false;}
}
pollTerminalBridge();
terminalPollTimer=setInterval(pollTerminalBridge,450);
async function startVideoStream(){
 if(!screenActive||videoPeer||videoStarting)return;
 videoStarting=true;
 let pc=null;
 try{
  pc=new RTCPeerConnection({iceServers:[]});
  videoPeer=pc;
  const videoTransceiver=pc.addTransceiver('video',{direction:'recvonly'});
  try{
   const capabilities=RTCRtpReceiver.getCapabilities('video');
   if(videoTransceiver.setCodecPreferences&&capabilities&&capabilities.codecs){
    const h264=capabilities.codecs.filter(codec=>codec.mimeType.toLowerCase()==='video/h264');
    const other=capabilities.codecs.filter(codec=>codec.mimeType.toLowerCase()!=='video/h264');
    if(h264.length)videoTransceiver.setCodecPreferences(h264.concat(other));
   }
  }catch(e){}
  pc.ontrack=event=>{
   const stream=event.streams&&event.streams[0];
   if(stream){screenVideo.srcObject=stream;screenVideo.style.display='block';screen.style.display='none';screenVideo.onloadedmetadata=updateScreenPointer;screenVideo.play().catch(()=>{});updateScreenPointer();}
  };
  pc.onconnectionstatechange=()=>{
   if(pc.connectionState==='failed'){
    if(screenActive){
     stopVideoStream();
     videoRetries++;
     screenToggle.textContent='Видео прервано · переподключение…';
     scheduleVideoReconnect(Math.min(8000,1000+videoRetries*1000));
    }
   }else if(pc.connectionState==='disconnected'&&screenActive){
    screenToggle.textContent='Восстанавливаю видео…';
   }
  };
  const offer=await pc.createOffer();
  await pc.setLocalDescription(offer);
  await new Promise(resolve=>{
   if(pc.iceGatheringState==='complete')return resolve();
   const timeout=setTimeout(resolve,1800);
   pc.addEventListener('icegatheringstatechange',()=>{
    if(pc.iceGatheringState==='complete'){clearTimeout(timeout);resolve();}
   });
  });
  const response=await fetch('/video/offer?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({sdp:pc.localDescription.sdp})
  });
  const answer=await response.json();
  if(!response.ok||!answer.ok)throw new Error(answer.message||'WebRTC недоступен');
  await pc.setRemoteDescription({type:answer.type,sdp:answer.sdp});
  videoRetries=0;
  screenToggle.textContent='LIVE · видео';
 }catch(error){
  if(pc){try{pc.close();}catch(e){}}
  if(videoPeer===pc)videoPeer=null;
  screenVideo.srcObject=null;screenVideo.style.display='none';
  videoRetries++;
  screenToggle.textContent='Видео недоступно · переподключение…';
  scheduleVideoReconnect(Math.min(12000,2000+videoRetries*2000));
 }finally{videoStarting=false;}
}
function stopVideoStream(){
 if(reconnectTimer!==null){clearTimeout(reconnectTimer);reconnectTimer=null;}
 const pc=videoPeer;videoPeer=null;
 if(pc){try{pc.close();}catch(e){}}
 try{screenVideo.pause();screenVideo.srcObject=null;}catch(e){}
 screenVideo.style.display='none';
}
function startScreen(){
 // Screen mirroring is intentionally disabled: the iPhone is a touchpad, not a second TV display.
 screenActive=false;
 screenFrame.style.display='none';
 screenToggle.textContent='';
 stopVideoStream();
}

function sourcePoint(clientX,clientY){
 const rect=screenFrame.getBoundingClientRect();
 const fw=screenFrame.clientWidth,fh=screenFrame.clientHeight;
 const nw=screenVideo.videoWidth||screen.naturalWidth,nh=screenVideo.videoHeight||screen.naturalHeight;
 if(!nw||!nh||!fw||!fh)return null;
 const fit=Math.min(fw/nw,fh/nh);
 const imageW=nw*fit,imageH=nh*fit;
 const localX=(clientX-rect.left-screenFrame.clientLeft-fw/2-panX)/zoom+fw/2;
 const localY=(clientY-rect.top-screenFrame.clientTop-fh/2-panY)/zoom+fh/2;
 const x=Math.round((localX-(fw-imageW)/2)/fit);
 const y=Math.round((localY-(fh-imageH)/2)/fit);
 if(x<0||y<0||x>=nw||y>=nh)return null;
 return {x,y};
}
const tabNames=['remote','apps','files','terminal'];
function selectTab(name){
 if(name==='files'&&location.pathname!=='/files-ui'){
  location.href='/files-ui?k='+encodeURIComponent(token)+'&tab=files';
  return;
 }
 tabNames.forEach(tab=>{
  document.getElementById(tab+'-panel').style.display=tab===name?'block':'none';
  document.getElementById('tab-'+tab).classList.toggle('active',tab===name);
 });
 if(name==='apps')loadApps();
 if(name==='files')loadFiles(document.getElementById('files-path').value||'/storage/emulated/0');
}
tabNames.forEach(name=>document.getElementById('tab-'+name).addEventListener('click',()=>selectTab(name)));
if(initialTab==='files')selectTab('files');
// No screen mirroring or MediaProjection prompt: Safari is the control surface only.

async function loadApps(){
 const list=document.getElementById('apps-list');
 list.textContent='Загружаю список…';
 try{
  const response=await fetch('/apps?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();
  if(!data.ok)throw new Error(data.message||'Ошибка списка');
  renderApps(data.apps||[]);
 }catch(error){list.textContent='Не удалось получить список приложений.';}
}
let remoteAppsCache=[],remoteAppsFavoritesOnly=false;
function renderApps(apps){
 remoteAppsCache=apps||[];
 const list=document.getElementById('apps-list'),filter=document.getElementById('apps-search').value.trim().toLowerCase();
 list.replaceChildren();
 const filtered=remoteAppsCache.filter(app=>(!remoteAppsFavoritesOnly||app.favorite)&&
  (app.label+' '+app.package).toLowerCase().includes(filter));
 if(!filtered.length){list.textContent=remoteAppsFavoritesOnly?'В избранном пока нет приложений.':'Нет приложений, отображаемых на главном экране ТВ.';return;}
 filtered.forEach(app=>{
  const row=document.createElement('div');row.className='manage-row app-row';
  const meta=document.createElement('div');meta.className='meta';
  const title=document.createElement('strong');title.textContent=app.label||app.package;
  const detail=document.createElement('small');detail.textContent=app.package+' · '+(app.system?'системное':'пользовательское');
  meta.append(title,detail);row.append(meta);
  const favorite=document.createElement('button');favorite.type='button';favorite.className='app-favorite';
  favorite.textContent=app.favorite?'★':'☆';favorite.setAttribute('aria-label',app.favorite?'Убрать из избранного':'Добавить в избранное');
  favorite.setAttribute('aria-pressed',String(!!app.favorite));favorite.title=app.favorite?'Убрать из избранного':'Добавить в избранное';
  favorite.addEventListener('click',()=>setAppFavorite(app,favorite));row.append(favorite);
  const launch=document.createElement('button');launch.className='app-launch';launch.textContent='Открыть';launch.disabled=!app.launchable||!app.enabled;
  launch.addEventListener('click',()=>launchApp(app.package));row.append(launch);list.append(row);
 });
}
document.getElementById('apps-filter-all').addEventListener('click',()=>{
 remoteAppsFavoritesOnly=false;
 document.getElementById('apps-filter-all').classList.add('active');
 document.getElementById('apps-filter-favorites').classList.remove('active');
 renderApps(remoteAppsCache);
});
document.getElementById('apps-filter-favorites').addEventListener('click',()=>{
 remoteAppsFavoritesOnly=true;
 document.getElementById('apps-filter-favorites').classList.add('active');
 document.getElementById('apps-filter-all').classList.remove('active');
 renderApps(remoteAppsCache);
});
async function launchApp(packageName){
 try{
  const response=await fetch('/apps/launch?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:packageName})});
  const result=await response.json();status.textContent=result.message||'Запрос отправлен';
 }catch(error){status.textContent='Не удалось запустить приложение';}
}
async function setAppFavorite(app,button){
 const next=!app.favorite;button.disabled=true;
 try{
  const response=await fetch('/apps/favorite?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:app.package,favorite:next})});
  const result=await response.json();if(!response.ok||!result.ok)throw new Error(result.message||'Не удалось сохранить');
  app.favorite=next;button.textContent=next?'★':'☆';button.setAttribute('aria-label',next?'Убрать из избранного':'Добавить в избранное');
  button.setAttribute('aria-pressed',String(next));button.title=next?'Убрать из избранного':'Добавить в избранное';
  if(remoteAppsFavoritesOnly&&!next)renderApps(remoteAppsCache);
 }catch(error){status.textContent=error.message||'Ошибка избранного';}
 finally{button.disabled=false;}
}
document.getElementById('apps-refresh').addEventListener('click',loadApps);
document.getElementById('apps-search').addEventListener('input',()=>renderApps(remoteAppsCache));

const FILES_ROOT='/storage/emulated/0';
let filesCurrentPath=FILES_ROOT,filesEntries=[],filesSelected=null,filesMultiSelected=new Set(),filesCategory='all',filesSortDescending=false;
let filesPickerPath=FILES_ROOT,filesPickerResolve=null;
let filesViewMode='list',filesThemeMode='auto';
try{filesViewMode=localStorage.getItem('radik.files.view')==='grid'?'grid':'list';filesThemeMode=['auto','light','dark'].includes(localStorage.getItem('radik.files.theme'))?localStorage.getItem('radik.files.theme'):'auto';}catch(ignore){}
function filesApplyViewMode(){
 const list=document.getElementById('files-list');
 list.classList.toggle('files-grid-view',filesViewMode==='grid');
 document.getElementById('files-view-list').setAttribute('aria-pressed',String(filesViewMode==='list'));
 document.getElementById('files-view-grid').setAttribute('aria-pressed',String(filesViewMode==='grid'));
}
function filesApplyThemeMode(){
 document.getElementById('files-panel').dataset.theme=filesThemeMode;
 document.getElementById('files-theme-toggle').textContent='Тема: '+({auto:'авто',light:'светлая',dark:'тёмная'}[filesThemeMode]);
}
filesApplyViewMode();filesApplyThemeMode();
document.getElementById('files-view-list').addEventListener('click',()=>{filesViewMode='list';try{localStorage.setItem('radik.files.view',filesViewMode);}catch(ignore){}filesApplyViewMode();});
document.getElementById('files-view-grid').addEventListener('click',()=>{filesViewMode='grid';try{localStorage.setItem('radik.files.view',filesViewMode);}catch(ignore){}filesApplyViewMode();});
document.getElementById('files-theme-toggle').addEventListener('click',()=>{filesThemeMode=filesThemeMode==='auto'?'light':filesThemeMode==='light'?'dark':'auto';try{localStorage.setItem('radik.files.theme',filesThemeMode);}catch(ignore){}filesApplyThemeMode();});
function filesCanModify(path){return path===FILES_ROOT||path.startsWith(FILES_ROOT+'/');}
function filesType(entry){
 if(entry.directory)return 'folders';
 const ext=(entry.name.split('.').pop()||'').toLowerCase();
 if(['mp4','mkv','avi','mov','webm','m4v','mpeg','mpg'].includes(ext))return 'video';
 if(['jpg','jpeg','png','gif','webp','bmp','heic','avif'].includes(ext))return 'photo';
 if(['mp3','m4a','aac','flac','wav','ogg','opus'].includes(ext))return 'music';
 if(ext==='apk')return 'apk';
 if(['pdf','txt','doc','docx','xls','xlsx','ppt','pptx','rtf','odt'].includes(ext))return 'docs';
 return 'other';
}
function filesIcon(entry){if(entry.directory)return '📁';return ({video:'🎬',photo:'🖼️',music:'🎵',apk:'📦',docs:'📄'})[filesType(entry)]||'📃';}
function filesSize(bytes){const n=Number(bytes||0);if(n<1024)return n+' Б';if(n<1048576)return (n/1024).toFixed(1)+' КБ';if(n<1073741824)return (n/1048576).toFixed(2)+' МБ';return (n/1073741824).toFixed(2)+' ГБ';}
function filesTransferSize(bytes){return (Number(bytes||0)/1048576).toFixed(2)+' МБ';}
function filesUpdateSelectionUi(){
 const count=filesMultiSelected.size;
 const bulk=document.getElementById('files-bulk-open');
 const all=document.getElementById('files-select-all');
 if(bulk){bulk.textContent='Действия · '+count;bulk.disabled=count===0;}
 if(all)all.textContent=count===filesEntries.length&&count>0?'Снять выбор':'Выбрать всё';
}
function filesFullPath(entry){return (filesCurrentPath==='/'?'':filesCurrentPath)+'/'+entry.name;}
async function filesPost(route,payload){
 const response=await fetch(route+'?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
 const result=await response.json();if(!response.ok||!result.ok)throw new Error(result.message||'Операция не выполнена');return result;
}
async function filesAction(route,payload,refreshPath){
 const statusEl=document.getElementById('files-operation-status');statusEl.textContent='Выполняю…';
 try{const result=await filesPost(route,payload);statusEl.textContent=result.message||'Готово';await loadFiles(refreshPath||filesCurrentPath);}
 catch(error){statusEl.textContent=error.message||'Ошибка операции';}
}
function filesCloseInfo(){
 const panel=document.getElementById('files-info');
 if(panel)panel.style.display='none';
}
function filesBulkToggle(entry){
 const path=filesFullPath(entry);
 if(filesMultiSelected.has(path))filesMultiSelected.delete(path);else filesMultiSelected.add(path);
 filesRender();
 filesUpdateSelectionUi();
}
function filesShowMultiActions(){
 const panel=document.getElementById('files-info');panel.replaceChildren();panel.style.display='block';
 const icon=document.createElement('div');icon.className='files-info-icon';icon.textContent='☑️';
 const title=document.createElement('h3');title.textContent='Выбрано объектов: '+filesMultiSelected.size;
 const note=document.createElement('p');note.textContent='Действия применяются ко всем отмеченным файлам и папкам.';
 const close=document.createElement('button');close.type='button';close.className='files-info-close';close.textContent='Закрыть';close.addEventListener('click',filesCloseInfo);
 panel.append(icon,title,note,close);
 const actions=document.createElement('div');actions.className='files-info-actions';panel.append(actions);
 const addAction=(label,fn,primary=false)=>{const button=document.createElement('button');button.type='button';if(primary)button.className='files-action-primary';button.textContent=label;button.addEventListener('click',fn);actions.append(button);};
 const selectedPaths=Array.from(filesMultiSelected);
 const writable=filesCanModify(filesCurrentPath)&&selectedPaths.length>0;
 if(writable){
  addAction('Копировать выбранное',async()=>{
   const dest=prompt('Папка назначения',filesCurrentPath);if(!dest)return;
   await filesBulkRun('/files/copy',dest,'Копирование');
  },true);
  addAction('Переместить выбранное',async()=>{
   const dest=await filesChooseDestination(filesCurrentPath);if(!dest)return;
   await filesBulkRun('/files/move',dest,'Перемещение');
  });
   addAction('Удалить выбранное',async()=>{
    if(!confirm('Безвозвратно удалить '+selectedPaths.length+' объектов? Это действие нельзя отменить.'))return;
    await filesBulkRun('/files/delete',null,'Удаление');
   });
 }
 addAction('Снять выделение',()=>{filesMultiSelected.clear();filesRender();filesUpdateSelectionUi();filesCloseInfo();});
}
async function filesBulkRun(route,destination,label){
 const paths=Array.from(filesMultiSelected);
 const statusEl=document.getElementById('files-operation-status');
 let completed=0;
 try{
  for(const path of paths){
   statusEl.textContent=label+': '+(completed+1)+' из '+paths.length;
   const payload={path};
   if(destination!==null)payload.destination=destination;
   await filesPost(route,payload);
   completed++;
  }
  filesMultiSelected.clear();filesSelected=null;filesCloseInfo();statusEl.textContent='Готово: обработано '+completed+' объектов';await loadFiles(filesCurrentPath);
 }catch(error){
  statusEl.textContent=label+': обработано '+completed+' из '+paths.length+'. '+(error.message||'Ошибка');
  await loadFiles(filesCurrentPath);
 }
}
function filesShowInfo(entry){
 filesSelected=entry;
 const panel=document.getElementById('files-info');panel.replaceChildren();panel.style.display='block';
 const close=document.createElement('button');close.type='button';close.className='files-info-close';close.textContent='Закрыть';close.addEventListener('click',filesCloseInfo);
 const icon=document.createElement('div');icon.className='files-info-icon';icon.textContent=filesIcon(entry);
 const title=document.createElement('h3');title.textContent=entry.name;
 const type=document.createElement('p');type.textContent='Тип: '+(entry.directory?'Папка':filesType(entry).toUpperCase());
 const size=document.createElement('p');size.textContent='Размер: '+(entry.directory?'—':filesSize(entry.size));
 const path=document.createElement('p');path.textContent='Путь: '+filesFullPath(entry);
 panel.append(close,icon,title,type,size,path);
 const actions=document.createElement('div');actions.className='files-info-actions';panel.append(actions);
 const addAction=(label,fn,primary=false)=>{const button=document.createElement('button');button.type='button';if(primary)button.className='files-action-primary';button.textContent=label;button.addEventListener('click',fn);actions.append(button);};
 addAction(filesMultiSelected.has(filesFullPath(entry))?'Убрать из выбора':'Добавить в выбор',()=>{filesBulkToggle(entry);if(filesMultiSelected.size)filesShowMultiActions();else filesCloseInfo();});
 if(entry.directory)addAction('Открыть папку',()=>{filesCloseInfo();loadFiles(filesFullPath(entry));},true);
 else{
  addAction('Открыть на ТВ',async()=>{
   const isApk=filesType(entry)==='apk';
   if(isApk&&!confirm('Передать APK системному установщику Android? Подтверждение установки появится на телевизоре.'))return;
   filesCloseInfo();
   const statusEl=document.getElementById('files-operation-status');
   statusEl.textContent=isApk?'Запускаю системный установщик на ТВ…':'Открываю файл на ТВ…';
   try{
    const result=await filesPost('/files/open',{path:filesFullPath(entry)});
    statusEl.textContent=result.message||'Запрос передан телевизору.';
   }catch(error){statusEl.textContent=error.message||'Не удалось открыть файл на ТВ';}
  },true);
  const download=document.createElement('button');download.type='button';download.textContent='Скачать на iPhone';
  download.addEventListener('click',()=>{location.href='/file?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(filesFullPath(entry));});actions.append(download);
 }
 const writable=filesCanModify(filesCurrentPath);
 if(writable){
  addAction('Переименовать',()=>{const name=prompt('Новое имя',entry.name);if(name&&name!==entry.name){filesCloseInfo();filesAction('/files/rename',{path:filesFullPath(entry),name});}});
  addAction('Копировать',()=>{const dest=prompt('Папка назначения',filesCurrentPath);if(dest){filesCloseInfo();filesAction('/files/copy',{path:filesFullPath(entry),destination:dest});}});
  addAction('Переместить',async()=>{const dest=await filesChooseDestination(filesCurrentPath);if(dest){filesCloseInfo();filesAction('/files/move',{path:filesFullPath(entry),destination:dest});}});
  addAction('Удалить безвозвратно',()=>{if(confirm('Безвозвратно удалить «'+entry.name+'»? Это действие нельзя отменить.')){filesCloseInfo();filesAction('/files/delete',{path:filesFullPath(entry)});}});
 }
}
function filesChooseDestination(startPath){
 return new Promise(resolve=>{
  filesPickerResolve=resolve;filesPickerPath=filesCanModify(startPath)?startPath:FILES_ROOT;
  document.getElementById('files-picker-backdrop').hidden=false;
  filesPickerLoad(filesPickerPath);
 });
}
function filesPickerClose(value){
 document.getElementById('files-picker-backdrop').hidden=true;
 const resolve=filesPickerResolve;filesPickerResolve=null;
 if(resolve)resolve(value);
}
async function filesPickerLoad(path){
 const list=document.getElementById('files-picker-list'),pathLabel=document.getElementById('files-picker-path');
 document.getElementById('files-picker-confirm').disabled=true;
 list.replaceChildren();list.textContent='Загружаю папки…';
 try{
  const response=await fetch('/files?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(path),{cache:'no-store'});
  const data=await response.json();if(!response.ok||!data.ok||!filesCanModify(data.path))throw new Error(data.message||'Папка недоступна');
  filesPickerPath=data.path;pathLabel.textContent=data.path;list.replaceChildren();
  const folders=(data.entries||[]).filter(entry=>entry.directory).sort((a,b)=>a.name.localeCompare(b.name,'ru'));
  if(!folders.length){const empty=document.createElement('div');empty.className='files-empty';empty.textContent='В этой папке нет вложенных папок.';list.append(empty);}
  folders.forEach(entry=>{
   const button=document.createElement('button');button.type='button';button.className='files-picker-item';
   button.textContent='📁  '+entry.name+'  ›';button.addEventListener('click',()=>filesPickerLoad(filesFullPathFor(entry,data.path)));
   list.append(button);
  });
  document.getElementById('files-picker-up').disabled=filesPickerPath===FILES_ROOT;
  document.getElementById('files-picker-confirm').disabled=false;
 }catch(error){document.getElementById('files-picker-confirm').disabled=true;list.replaceChildren();const message=document.createElement('div');message.className='files-empty';message.textContent=error.message||'Не удалось прочитать папки';list.append(message);}
}
function filesFullPathFor(entry,parent){return (parent==='/'?'':parent)+'/'+entry.name;}
document.getElementById('files-picker-up').addEventListener('click',()=>{
 if(filesPickerPath===FILES_ROOT)return;
 const parent=filesPickerPath.substring(0,filesPickerPath.lastIndexOf('/'))||'/';
 filesPickerLoad(parent==='/'?FILES_ROOT:parent);
});
document.getElementById('files-picker-cancel').addEventListener('click',()=>filesPickerClose(null));
document.getElementById('files-picker-confirm').addEventListener('click',()=>filesPickerClose(filesPickerPath));
document.getElementById('files-picker-backdrop').addEventListener('click',event=>{if(event.target.id==='files-picker-backdrop')filesPickerClose(null);});
function filesRender(){
 const list=document.getElementById('files-list'),query=(document.getElementById('files-search').value||'').trim().toLocaleLowerCase('ru');
 list.replaceChildren();
 let entries=filesEntries.filter(entry=>(filesCategory==='all'||(filesCategory==='folders'?(entry.directory||filesType(entry)==='other'):filesType(entry)===filesCategory))&&(entry.name||'').toLocaleLowerCase('ru').includes(query));
 entries.sort((a,b)=>(a.directory===b.directory?0:a.directory?-1:1)||a.name.localeCompare(b.name,'ru'));
 if(filesSortDescending)entries.reverse();
 if(!entries.length){const empty=document.createElement('div');empty.className='files-empty';empty.textContent='В этой папке ничего нет.';list.append(empty);return;}
 entries.forEach(entry=>{
  const path=filesFullPath(entry);
  const selected=filesMultiSelected.has(path);
  const row=document.createElement('div');row.className='manage-row'+(selected?' multi-selected':'');row.tabIndex=0;row.setAttribute('role','button');row.setAttribute('aria-label',entry.name);
  const meta=document.createElement('div');meta.className='meta';
  const title=document.createElement('strong');title.textContent=filesIcon(entry)+'  '+entry.name;
  const detail=document.createElement('small');detail.textContent=entry.directory?'Папка':filesSize(entry.size);
  meta.append(title,detail);row.append(meta);
  const actions=document.createElement('div');actions.className='files-context';
  const select=document.createElement('button');select.type='button';select.textContent=selected?'✓':'○';select.setAttribute('aria-label',selected?'Убрать из выбора':'Выбрать файл');select.setAttribute('aria-pressed',String(selected));
  select.addEventListener('click',event=>{event.stopPropagation();filesBulkToggle(entry);});
  actions.append(select);row.append(actions);
  row.addEventListener('click',()=>{
   if(entry.directory)loadFiles(path);else filesShowInfo(entry);
  });
  row.addEventListener('contextmenu',event=>{event.preventDefault();filesShowInfo(entry);});
  row.addEventListener('keydown',event=>{
   if(event.target!==row)return;
   if(event.key==='ArrowDown'||event.key==='ArrowUp'){
    event.preventDefault();const rows=Array.from(document.querySelectorAll('#files-list .manage-row'));const index=rows.indexOf(row);
    rows[Math.max(0,Math.min(rows.length-1,index+(event.key==='ArrowDown'?1:-1))) ]?.focus();
   }else if(event.key==='Enter'){
    event.preventDefault();if(entry.directory)loadFiles(path);else filesShowInfo(entry);
   }else if(event.key===' '){event.preventDefault();filesBulkToggle(entry);}
  });
  list.append(row);
 });
}
async function loadFiles(path){
 const list=document.getElementById('files-list');list.innerHTML='<div class="files-empty">Читаю каталог…</div>';
 try{
  const response=await fetch('/files?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(path),{cache:'no-store'});
  const data=await response.json();if(!data.ok)throw new Error(data.message||'Каталог недоступен');
  filesCurrentPath=data.path;filesEntries=data.entries||[];filesSelected=null;filesMultiSelected.clear();filesCloseInfo();filesUpdateSelectionUi();
  document.getElementById('files-path').value=data.path;
  document.getElementById('files-crumb').textContent=(data.path===FILES_ROOT?'Внутренняя память':data.path.split('/').filter(Boolean).join(' / '))+' · '+data.path;
  const writable=filesCanModify(data.path);
  document.getElementById('files-new-folder').disabled=!writable;
  document.getElementById('files-upload-button').disabled=!writable;
  document.getElementById('files-info').innerHTML='<div class="files-info-icon">📂</div><h3>Выбери файл или папку</h3><p>Здесь появятся тип, размер и полный путь выбранного объекта.</p>';
  filesRender();
 }catch(error){list.innerHTML='';const empty=document.createElement('div');empty.className='files-empty';empty.textContent=error.message||'Каталог недоступен. Проверь root и путь.';list.append(empty);}
}
document.getElementById('files-go').addEventListener('click',()=>loadFiles(document.getElementById('files-path').value.trim()));
document.getElementById('files-path').addEventListener('keydown',event=>{if(event.key==='Enter')loadFiles(event.currentTarget.value.trim());});
document.getElementById('files-up').addEventListener('click',()=>{const path=filesCurrentPath;loadFiles(path==='/'?'/':path.substring(0,path.lastIndexOf('/'))||'/');});
document.getElementById('files-new-folder').addEventListener('click',()=>{const name=prompt('Имя новой папки');if(name)filesAction('/files/folder',{parent:filesCurrentPath,name});});
document.getElementById('files-sort').addEventListener('click',()=>{filesSortDescending=!filesSortDescending;document.getElementById('files-sort').textContent='Сортировка: имя '+(filesSortDescending?'↓':'↑');filesRender();});
document.getElementById('files-select-all').addEventListener('click',()=>{if(filesMultiSelected.size===filesEntries.length&&filesEntries.length)filesMultiSelected.clear();else filesEntries.forEach(entry=>filesMultiSelected.add(filesFullPath(entry)));filesRender();filesUpdateSelectionUi();if(filesMultiSelected.size)filesShowMultiActions();else filesCloseInfo();});
document.getElementById('files-bulk-open').addEventListener('click',()=>{if(filesMultiSelected.size)filesShowMultiActions();});
document.getElementById('files-search').addEventListener('input',filesRender);
document.querySelectorAll('.files-category').forEach(button=>button.addEventListener('click',()=>{filesCategory=button.dataset.category;document.querySelectorAll('.files-category').forEach(item=>item.classList.toggle('active',item===button));filesRender();}));
const filesUploadInput=document.getElementById('files-upload-input');
document.getElementById('files-upload-button').addEventListener('click',()=>filesUploadInput.click());
filesUploadInput.addEventListener('change',async()=>{
 const file=filesUploadInput.files&&filesUploadInput.files[0];if(!file)return;
 const statusEl=document.getElementById('files-operation-status');const progress=document.getElementById('files-transfer-progress');const progressLabel=document.getElementById('files-transfer-label');let uploadId='';
 try{
  if(file.size<1||file.size>128*1024*1024)throw new Error('Максимальный размер файла — 128 МБ');
  statusEl.textContent='Подготавливаю загрузку…';progress.hidden=false;progress.value=0;progressLabel.textContent='0%';
  const start=await filesPost('/files/upload/start',{parent:filesCurrentPath,name:file.name,size:file.size});uploadId=start.uploadId;
  const transferStartedAt=Date.now();
  const chunkSize=256*1024;
  for(let offset=0;offset<file.size;offset+=chunkSize){
   const buffer=await file.slice(offset,Math.min(file.size,offset+chunkSize)).arrayBuffer();const bytes=new Uint8Array(buffer);let binary='';
   for(let i=0;i<bytes.length;i+=1)binary+=String.fromCharCode(bytes[i]);
   await filesPost('/files/upload/chunk',{uploadId,data:btoa(binary)});
   const transferred=Math.min(file.size,offset+bytes.length);
   const elapsedSeconds=Math.max(0.001,(Date.now()-transferStartedAt)/1000);
   const speed=(transferred/1048576)/elapsedSeconds;
   const percent=Math.min(100,Math.round(transferred/file.size*100));
   progress.value=percent;progressLabel.textContent=percent+'% · '+filesTransferSize(transferred)+' из '+filesTransferSize(file.size);
   statusEl.textContent='Загружено '+filesTransferSize(transferred)+' из '+filesTransferSize(file.size)+' · '+speed.toFixed(2)+' МБ/с';
  }
  const done=await filesPost('/files/upload/finish',{uploadId});uploadId='';
  progress.value=100;progressLabel.textContent='100% · Загрузка завершена';
  statusEl.textContent=done.message||'Файл загружен';await loadFiles(filesCurrentPath);
 }catch(error){if(uploadId){try{await filesPost('/files/upload/cancel',{uploadId});}catch(ignore){}}statusEl.textContent=error.message||'Не удалось загрузить файл';}
 finally{filesUploadInput.value='';progress.hidden=true;}
});
let healthTimer=null,healthBusy=false;
async function checkConnection(){
 if(healthBusy||document.visibilityState==='hidden')return;
 healthBusy=true;
 const controller=new AbortController();
 const timeout=setTimeout(()=>controller.abort(),4000);
 try{
  const response=await fetch('/health?k='+encodeURIComponent(token)+'&t='+Date.now(),{
   cache:'no-store',signal:controller.signal
  });
  if(!response.ok)throw new Error('HTTP '+response.status);
  const result=await response.json();
  if(!result.ok)throw new Error('remote unavailable');
  status.textContent='● Пульт подключён · системный тачпад готов';
  status.style.color='#21c77a';
 }catch(e){
  status.textContent='Нет связи · переподключение…';
  status.style.color='#ffb020';
 }finally{
  clearTimeout(timeout);
  healthBusy=false;
 }
}
checkConnection();
async function checkProtocol(){
 const el=document.getElementById('protocol-status');
 try{
  const response=await fetch('/protocol/status?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();
  el.textContent='myRemote / Android TV Remote: '+data.message;
  el.style.color=data.sessionPort?'#55d8c8':'#9fb4c4';
 }catch(error){el.textContent='myRemote / Android TV Remote: проверка недоступна';}
}
checkProtocol();
healthTimer=setInterval(checkConnection,15000);
document.addEventListener('visibilitychange',()=>{if(document.visibilityState!=='hidden')checkConnection();});
window.addEventListener('pageshow',()=>{checkConnection();if(location.pathname!=='/files-ui'&&!screenActive)startScreen();});
window.addEventListener('pagehide',()=>{
 screenActive=false;
 stopVideoStream();
 if(healthTimer!==null)clearInterval(healthTimer);
 healthTimer=null;
 stopStatePolling();
});
</script></body></html>
""".trimIndent()

    override fun onDestroy() {
        RadikWebFileManager.clearPendingUploads()
        serverReady = false
        serverUrl = ""
        try { serverSocket?.close() } catch (_: Exception) { }
        worker?.interrupt()
        synchronized(mouseInjectorLock) { stopMouseInjectorLocked() }
        synchronized(adbInputLock) { stopAdbInputServerLocked() }
        mainHandler.removeCallbacks(releaseWakeLocksTask)
        mainHandler.removeCallbacks(serviceWatchdog)
        mainHandler.post { cursorOverlay?.hide(); cursorOverlay = null }
        hideSoftStandbyOverlay()
        softStandbyActive = false
        if (displayPowerReceiverRegistered) {
            try { unregisterReceiver(displayPowerReceiver) } catch (_: Exception) { }
            displayPowerReceiverRegistered = false
        }
        releaseRemoteWakeLocks()
        localCommandExecutor.shutdownNow()
        try { assistantTts?.stop(); assistantTts?.shutdown() } catch (_: Exception) { }
        assistantTts = null
        assistantTtsReady = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile var serverReady: Boolean = false
            private set
        @Volatile var serverUrl: String = ""
            private set
        private const val CHANNEL_ID = "radik_control_service"
        private const val NOTIFICATION_ID = 2402
        const val ACTION_LOCAL_COMMAND = "com.lighttv.launcher.LOCAL_REMOTE_COMMAND"
        const val EXTRA_LOCAL_COMMAND = "local_remote_command"
        private const val SERVER_PORT = 8765
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private val keyEvents = mapOf(
            "UP" to "19", "DOWN" to "20", "LEFT" to "21", "RIGHT" to "22",
            "OK" to "23", "BACK" to "4", "HOME" to "3", "MENU" to "82",
            "VOL_UP" to "24", "VOL_DOWN" to "25", "MUTE" to "164",
            "PLAY_PAUSE" to "85", "SEEK_BACK" to "89", "SEEK_FORWARD" to "90", "POWER" to "POWER"
        )
    }
}
