package com.lighttv.launcher

import android.app.Notification
import com.radik.assistant.AssistantIntent
import com.radik.assistant.AssistantIntentParser
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.Handler
import android.os.PowerManager
import android.media.AudioManager
import android.net.wifi.WifiManager
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ConcurrentHashMap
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
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var token: String = ""
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiWakeLock: WifiManager.WifiLock? = null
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
    @Volatile private var remoteSleeping = false
    @Volatile private var cachedDisplaySize: Pair<Int, Int>? = null
    @Volatile private var cinemaPackage: String = ""
    @Volatile private var cinemaLastSeenAt: Long = 0L
    @Volatile private var lastCommandSequence: Long = 0L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val releaseWakeLocksTask = Runnable { releaseRemoteWakeLocks() }
    private val serviceWatchdog = object : Runnable {
        override fun run() {
            if (worker?.isAlive != true) startServerIfNeeded()
            if (cpuWakeLock?.isHeld != true || wifiWakeLock?.isHeld != true) acquireRemoteWakeLocks()
            val host = localIpv4()
            if (host != "127.0.0.1" && serverSocket?.isClosed == false) {
                serverUrl = "http://$host:$SERVER_PORT/?k=$token"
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
        startServerIfNeeded()
        // Keep the foreground remote reachable while the TV display is asleep.
        acquireRemoteWakeLocks()
        mainHandler.removeCallbacks(serviceWatchdog)
        mainHandler.postDelayed(serviceWatchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startServerIfNeeded()
        acquireRemoteWakeLocks()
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
            .setContentText("Веб-пульт Safari доступен в локальной сети")
            .setOngoing(true)
            .build()
    }

    @Synchronized private fun startServerIfNeeded() {
        if (worker?.isAlive == true) return
        try { serverSocket?.close() } catch (_: Exception) { }
        serverReady = false
        worker = Thread({
            try {
                val socket = ServerSocket(SERVER_PORT, 24, java.net.InetAddress.getByName("0.0.0.0"))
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
                respond(client, 200, "application/json; charset=utf-8", """{"ok":true}""")
                return
            }
            if (method == "POST" && path == "/text/sync") {
                val payload = readJsonBody(reader, headers, 4096)
                val text = payload?.optString("text", "") ?: ""
                val sequence = payload?.optLong("sequence", -1L) ?: -1L
                val selectionStart = payload?.optInt("selectionStart", text.length) ?: text.length
                val selectionEnd = payload?.optInt("selectionEnd", selectionStart) ?: selectionStart
                val ok = processRemoteTextSync(sequence, text, selectionStart, selectionEnd)
                val result = JSONObject().put("ok", ok).put("sequence", sequence)
                if (!ok) result.put("message", "Поле ввода ТВ недоступно или синхронизация отклонена")
                respond(client, if (ok) 200 else 409, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/state") {
                respond(client, 200, "application/json; charset=utf-8", readRemoteState().toString())
                return
            }
            if (method == "GET" && path == "/manifest.webmanifest") {
                val manifest = """{"id":"/?k=$token","name":"Radik Control","short_name":"Radik","start_url":"/?k=$token","scope":"/","display":"standalone","background_color":"#101820","theme_color":"#101820"}"""
                respond(client, 200, "application/manifest+json; charset=utf-8", manifest)
                return
            }
            if (method == "GET" && path == "/") {
                respond(client, 200, "text/html; charset=utf-8", remoteHtml())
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
            if (method == "GET" && path == "/diagnostics") {
                respond(client, 200, "application/json; charset=utf-8", collectRemoteDiagnostics().toString())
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
            if (method == "POST" && path == "/volume/set") {
                val payload = readJsonBody(reader, headers, 512)
                val percent = payload?.optInt("percent", -1) ?: -1
                val ok = setMediaVolumePercent(percent)
                val result = JSONObject().put("ok", ok).put("percent", percent.coerceIn(0, 100))
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/volume/mute") {
                val payload = readJsonBody(reader, headers, 512)
                val muted = payload?.optBoolean("muted", false) ?: false
                val ok = setMediaMuted(muted)
                val result = JSONObject().put("ok", ok).put("muted", muted)
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/apps/favorite") {
                val payload = readJsonBody(reader, headers, 1024)
                val packageName = payload?.optString("package").orEmpty()
                val favorite = payload?.optBoolean("favorite", false) ?: false
                val valid = packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))
                if (valid) getSharedPreferences("radik_launcher", MODE_PRIVATE).edit()
                    .putBoolean("fav_$packageName", favorite).apply()
                val result = JSONObject().put("ok", valid).put("favorite", favorite)
                respond(client, if (valid) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/file") {
                val filePath = query["path"] ?: ""
                val file = readRootFile(filePath)
                if (file != null) respondDownload(client, file.first, file.second)
                else respond(client, 400, "application/json; charset=utf-8",
                    JSONObject().put("ok", false).put("message", "Файл недоступен или превышает лимит 5 МБ").toString())
                return
            }
            if (method == "GET" && path == "/files") {
                val requestedPath = query["path"] ?: "/storage/emulated/0"
                val result = listRootDirectory(requestedPath)
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "GET" && path == "/screen") {
                val png = captureScreen()
                if (png != null) respondBytes(client, 200, "image/png", png)
                else respond(client, 503, "text/plain; charset=utf-8", "Снимок экрана недоступен")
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
                val sequence = payload.optLong("sequence", -1L)
                // Serialize sequence validation and execution so concurrent Safari
                // requests cannot overtake a POWER transition.
                val ok = processRemoteCommand(sequence, command)
                if (ok == null) {
                    respond(client, 409, "application/json", """{"ok":false,"stale":true}""")
                    return
                }
                respond(client, if (ok) 200 else 400, "application/json", """{"ok":$ok,"sleeping":$remoteSleeping}""")
                return
            }
            respond(client, 404, "text/plain", "Not found")
        }
    }

    @Synchronized
    private fun processRemoteCommand(sequence: Long, command: String): Boolean? {
        if (!acceptCommandSequence(sequence)) return null
        val text = if (command.startsWith("TEXT:")) command.removePrefix("TEXT:") else null
        if (command != "POWER" && !refreshRemotePowerState()) return false
        return when {
            text != null -> executeText(text)
            command == "CLEAR_TEXT" -> executeClearText()
            else -> keyEvents[command]?.let { executeKey(it) } ?: false
        }
    }

    @Volatile private var lastTextSyncSequence: Long = 0L

    @Synchronized
    private fun processRemoteTextSync(sequence: Long, text: String, selectionStart: Int, selectionEnd: Int): Boolean {
        if (sequence <= lastTextSyncSequence || sequence <= 0L) return false
        if (text.length > 512 || text.any { it == '\u0000' || (it.isISOControl() && it != '\n' && it != '\t') }) return false
        if (remoteSleeping) return false
        val start = selectionStart.coerceIn(0, text.length)
        val end = selectionEnd.coerceIn(start, text.length)
        val applied = RadiqKeyboardService.replaceRemoteText(text, start, end)
        if (applied) lastTextSyncSequence = sequence
        return applied
    }

    @Synchronized
    private fun acceptCommandSequence(sequence: Long): Boolean {
        if (sequence <= lastCommandSequence || sequence <= 0L) return false
        lastCommandSequence = sequence
        getSharedPreferences("radik_remote_pairing", MODE_PRIVATE)
            .edit().putLong("last_command_sequence", sequence).commit()
        return true
    }

    private fun captureScreen(): ByteArray? {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", "screencap -p")
                .redirectError(ProcessBuilder.Redirect.to(java.io.File("/dev/null"))).start()
            // Drain stdout before waitFor so a full pipe cannot block screencap.
            val png = process.inputStream.use { it.readBytes() }
            if (!process.waitFor(4, TimeUnit.SECONDS) || process.exitValue() != 0) {
                process.destroyForcibly()
                null
            } else {
                png.takeIf { it.size > 8 && it[0] == 0x89.toByte() && it[1] == 0x50.toByte() }
            }
        } catch (_: Exception) { null }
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
                val sizeMatch = Regex("(?:Physical|Override) size: (\\d+)x(\\d+)").find(sizeOutput)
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
            val deadline = System.currentTimeMillis() + 1800L
            while (System.currentTimeMillis() < deadline) {
                val line = responses.poll(250, TimeUnit.MILLISECONDS) ?: continue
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
                    val trace = mutableListOf<String>()
                    while (true) {
                        val detail = responses.poll(30, TimeUnit.MILLISECONDS) ?: break
                        if (detail.startsWith("RADIQ_TRACE:")) trace.add(detail.removePrefix("RADIQ_TRACE:"))
                    }
                    lastMouseInjectorError = (line.removePrefix("RADIQ_ERR:") + trace.joinToString(prefix = " | ", separator = " | ")).take(380)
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
        return sendAdbInputCommand("K $key 0 0") || runInputCommand(listOf("keyevent", key))
    }

    /**
     * Explicit sleep latch prevents commands from being executed after the display turns off.
     * The latch is cleared only after Android reports the TV interactive again.
     */
    private fun refreshRemotePowerState(): Boolean {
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
        if (remoteSleeping) {
            // While asleep, POWER is the only accepted command and means wake.
            val woke = wakeTelevision()
            if (woke) {
                remoteSleeping = false
            }
            return woke
        }

        return when (readWakefulness()) {
            true, null -> {
                // Acquire locks and latch BEFORE sending POWER, so subsequent requests are rejected.
                mainHandler.removeCallbacks(releaseWakeLocksTask)
                acquireRemoteWakeLocks()
                remoteSleeping = true
                val slept = runInputCommand(listOf("keyevent", "26")) // KEYCODE_POWER
                if (!slept) {
                    remoteSleeping = false
                    releaseRemoteWakeLocks()
                }
                slept
            }
            false -> {
                // TV was put to sleep by its physical remote; this command should wake it.
                acquireRemoteWakeLocks()
                val woke = wakeTelevision()
                remoteSleeping = !woke
                woke
            }
        }
    }

    /** Wake using Android's wake key, then fall back to POWER for vendor TV firmware. */
    private fun wakeTelevision(): Boolean {
        runInputCommand(listOf("keyevent", "224")) // KEYCODE_WAKEUP
        if (waitUntilInteractive(3_000L)) return true
        runInputCommand(listOf("keyevent", "26")) // KEYCODE_POWER fallback
        return waitUntilInteractive(2_000L)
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

    private fun acquireRemoteWakeLocks() {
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
        try {
            val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
            if (wifiWakeLock?.isHeld != true) {
                @Suppress("DEPRECATION")
                wifiWakeLock = wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "RadikControl:Wifi"
                ).apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) { }
    }

    private fun releaseRemoteWakeLocks() {
        try {
            cpuWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) { }
        try {
            wifiWakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) { }
        cpuWakeLock = null
        wifiWakeLock = null
    }



    /**
     * Active, non-destructive health check for the Safari remote on the TV itself.
     * Starts the two persistent input helpers but does not inject any key or pointer event.
     */
    private fun collectRemoteDiagnostics(): JSONObject {
        val rootUid = runRootOutput("id -u")?.trim().orEmpty()
        val sizeOutput = runRootOutput("wm size").orEmpty()
        val sizeMatch = Regex("(?:Physical|Override) size: (\\d+)x(\\d+)").find(sizeOutput)
        val width = sizeMatch?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
        val height = sizeMatch?.groupValues?.getOrNull(2)?.toIntOrNull() ?: 0

        val adbReady = synchronized(adbInputLock) { ensureAdbInputServerLocked() }
        val pointerReady = synchronized(mouseInjectorLock) { ensureMouseInjectorLocked() }
        val protocol = probeAndroidTvRemoteProtocol()

        return JSONObject()
            .put("ok", rootUid == "0" && adbReady && pointerReady)
            .put("root", rootUid == "0")
            .put("rootUid", rootUid.ifBlank { "unavailable" })
            .put("displayWidth", width)
            .put("displayHeight", height)
            .put("adbInputReady", adbReady)
            .put("adbInputError", if (adbReady) "" else lastAdbInputError)
            .put("systemPointerReady", pointerReady)
            .put("systemPointerError", if (pointerReady) "" else lastMouseInjectorError)
            .put("androidTvRemoteSessionPort", protocol.optBoolean("sessionPort"))
            .put("androidTvRemotePairingPort", protocol.optBoolean("pairingPort"))
            .put("androidTvRemotePaired", false)
            .put("note", "Проверка запускает помощники без нажатий. Закрытые порты Android TV Remote — отдельная функция прошивки и не блокируют локальный пульт Radik.")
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
            return JSONObject().put("ok", false).put("message",
                "Пока не распознала запрос. Я умею управлять телевизором и открывать поиск. Попробуй: «Открой YouTube» или «Найди погоду в Краснодаре».")
        }
        if (parsed is com.radik.assistant.ParseResult.NeedsClarification) {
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
        return JSONObject().put("ok", true).put("id", id).put("title", title)
            .put("details", details).put("requiresConfirmation", true)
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
            return JSONObject().put("ok", true).put("message", "Открыла поиск в интернете на iPhone.")
                .put("searchUrl", url)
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
        return JSONObject().put("ok", ok).put("message", message)
    }

    private fun normalizeAssistantAppName(value: String): String =
        value.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun readJsonBody(reader: BufferedReader, headers: Map<String, String>, maxLength: Int): JSONObject? {
        val length = (headers["content-length"] ?: "0").toIntOrNull() ?: return null
        if (length !in 2..maxLength) return null
        val body = readHttpBody(reader, length, maxLength) ?: return null
        return try { JSONObject(body) } catch (_: Exception) { null }
    }

    /** Package inventory and launch operations exposed to the paired Safari client. */
    private fun listInstalledApps(): JSONObject {
        val entries = org.json.JSONArray()
        return try {
            val prefs = getSharedPreferences("radik_launcher", MODE_PRIVATE)
            val intents = listOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            )
            val found = linkedMapOf<String, JSONObject>()
            intents.forEach { query ->
                packageManager.queryIntentActivities(query, android.content.pm.PackageManager.MATCH_ALL).forEach { info ->
                    val activity = info.activityInfo ?: return@forEach
                    val pkg = activity.packageName
                    if (pkg == packageName || !activity.enabled || !activity.exported ||
                        !activity.applicationInfo.enabled || prefs.getBoolean("hidden_$pkg", false) || found.containsKey(pkg)) return@forEach
                    val app = activity.applicationInfo
                    val label = try { info.loadLabel(packageManager).toString() } catch (_: Exception) { pkg }
                    val system = (app.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                        android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    found[pkg] = JSONObject().put("label", label).put("package", pkg)
                        .put("system", system).put("enabled", true).put("launchable", true)
                        .put("favorite", prefs.getBoolean("fav_$pkg", false))
                }
            }
            // Keep the Radik file manager as a first-class tile, matching the TV launcher.
            val fileManager = "$packageName.FileManagerActivity"
            found[fileManager] = JSONObject().put("label", "Проводник Радик").put("package", fileManager)
                .put("system", false).put("enabled", true).put("launchable", true)
                .put("favorite", prefs.getBoolean("fav_$packageName", false)).put("internal", true)
            found.values.sortedWith(compareByDescending<JSONObject> { it.optBoolean("favorite") }
                .thenBy { it.optString("label").lowercase() }).forEach { entries.put(it) }
            JSONObject().put("ok", true).put("apps", entries)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("message", error.message ?: "Не удалось получить список приложений")
                .put("apps", entries)
        }
    }

    private fun launchInstalledApp(packageName: String): Boolean {
        if (packageName == "${this.packageName}.FileManagerActivity") {
            return try {
                val intent = Intent(this, FileManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                true
            } catch (_: Exception) { false }
        }
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return false
        return try {
            val intent = packageManager.getLeanbackLaunchIntentForPackage(packageName)
                ?: packageManager.getLaunchIntentForPackage(packageName) ?: return false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
            true
        } catch (_: Exception) { false }
    }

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

    /**
     * Root-backed read-only directory listing. The browser never supplies shell fragments:
     * paths are absolute, bounded, and reject traversal/control characters before quoting.
     * Names are base64-encoded by the shell so spaces and Unicode survive the wire format.
     */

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
        return@synchronized try {
            writer.write(command)
            writer.newLine()
            writer.flush()
            val response = adbInputResponses?.poll(1200, TimeUnit.MILLISECONDS)
            when {
                response == "OK" -> {
                    lastAdbInputError = ""
                    adbInputProcess?.isAlive == true
                }
                response != null && response.startsWith("ERR") -> {
                    lastAdbInputError = response.take(300)
                    false
                }
                else -> {
                    lastAdbInputError = if (adbInputProcess?.isAlive == true) "ADB_INPUT_ACK_TIMEOUT" else "ADB_INPUT_PROCESS_EXITED"
                    stopAdbInputServerLocked()
                    false
                }
            }
        } catch (_: Exception) {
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
                val details = mutableListOf<String>()
                if (ready != null) details.add(ready)
                while (true) {
                    val detail = responses.poll() ?: break
                    details.add(detail)
                }
                lastAdbInputError = details.joinToString(" | ").take(220).ifBlank { "ADB_INPUT_READY_TIMEOUT" }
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

    private fun executeClearText(): Boolean {
        // Prefer the active IME's InputConnection: it clears the actual focused editor
        // without relying on vendor-specific Ctrl+A key injection.
        if (RadiqKeyboardService.clearRemoteText()) return true

        // Fallback for editors that do not expose an active Radiq InputConnection.
        val selected = sendAdbInputCommand("K 29 4096 0")
        if (!selected) return false
        return sendAdbInputCommand("K 67 0 0")
    }

    private fun executeText(value: String): Boolean {
        val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.isEmpty() || normalized.length > 512 ||
            normalized.any { it == '\u0000' || (it.isISOControl() && it != '\n' && it != '\t') }) {
            return false
        }
        // Prefer the active Radiq InputConnection (full Unicode, including Cyrillic).
        if (RadiqKeyboardService.submitRemoteText(normalized)) return true

        // Fallback for TVs where Radiq IME is not selected or the focused app has
        // not opened an InputConnection. Base64 keeps user text out of shell syntax.
        val encoded = Base64.encodeToString(normalized.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val shell = "input text \"$(printf '%s' '$encoded' | base64 -d)\""
        return sendAdbInputCommand("T $encoded") || runRootShellCommand(shell)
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

    private fun remoteHtml(): String = """
<!doctype html><html lang="ru"><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
<meta name="theme-color" content="#101820">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-title" content="Радик">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="mobile-web-app-capable" content="yes">
<link rel="manifest" href="/manifest.webmanifest?k=$token">
<title>Radiq</title>
<style>
*{box-sizing:border-box}body{margin:0;background:#101820;color:#fff;font:16px -apple-system,BlinkMacSystemFont,sans-serif;padding:16px;max-width:560px;margin:auto}
.status{font-size:12px;color:#9fb4c4;min-height:16px;margin:0 0 8px;text-align:center}
.screen-panel{margin:10px 0 16px;padding:10px;background:#172633;border:1px solid #40596b;border-radius:7px}
button{border:0;border-radius:5px;background:#0078d7;color:#fff;font-size:15px;min-height:52px;padding:10px 12px;touch-action:manipulation}
button:active{filter:brightness(1.2);transform:scale(.98)}
.tabs{display:grid;grid-template-columns:repeat(4,minmax(0,1fr));gap:6px;margin:8px 0 14px}
.tabs .tab{background:#263b4b;min-height:44px;padding:6px 3px;font-size:12px;font-weight:600}
.tabs .tab.active{background:#087f70}
#apk-panel,#apps-panel,#files-panel{display:none}\n.manage-card{background:#172633;border:1px solid #40596b;border-radius:7px;padding:12px;margin:10px 0}\n.manage-card input{width:100%;min-height:46px;border:1px solid #526a7a;border-radius:5px;background:#0c151d;color:#fff;padding:10px;font-size:14px}\n.manage-list{display:grid;gap:7px;margin-top:10px}\n.manage-row{display:flex;align-items:center;justify-content:space-between;gap:8px;background:#0c151d;border:1px solid #304858;border-radius:5px;padding:9px;min-height:52px}\n.manage-row .meta{min-width:0;overflow-wrap:anywhere;font-size:13px}\n.manage-row small{display:block;color:#9fb4c4;font-size:10px;margin-top:3px}\n.manage-row button{min-height:40px;padding:7px 10px;font-size:12px;flex-shrink:0}\n.manage-actions{display:grid;grid-template-columns:1fr 1fr;gap:7px;margin-top:8px}\n.manage-actions button{min-height:44px}
.apk-card{background:#172633;border:1px solid #40596b;border-radius:7px;padding:14px}
.apk-card h3{margin:2px 0 8px;font-size:18px}
.apk-card p{color:#b7c7d2;font-size:13px;line-height:1.45}
.apk-card label{display:block;font-size:13px;color:#b7c7d2;margin:14px 0 5px}
.apk-card input{width:100%;min-height:48px;border:1px solid #526a7a;border-radius:5px;background:#0c151d;color:#fff;padding:10px;font-size:14px}
.apk-card button{width:100%;margin-top:12px;font-weight:600}
#apk-download{background:#087f70}
#apk-install{background:#176b9b}
#apk-result{white-space:pre-wrap;overflow-wrap:anywhere;color:#d6e5ed;font-size:12px;line-height:1.5;margin-top:12px}
.apk-note{font-size:11px!important}

#screen-toggle{width:100%;background:#087f70;font-weight:600}
#screen-toggle.off{background:#23618b}
.screen-toolbar{display:grid;grid-template-columns:repeat(5,minmax(0,1fr));gap:6px;margin-top:8px}
.screen-toolbar button{min-height:42px;padding:7px 4px;font-size:13px;background:#176b9b}
.screen-frame{display:none;position:relative;width:100%;aspect-ratio:16/9;max-height:48vh;overflow:hidden;background:#000;margin-top:9px;border-radius:5px;touch-action:none;user-select:none;-webkit-user-select:none}
#screen{display:block;width:100%;height:100%;object-fit:contain;margin:0;transform-origin:center center;pointer-events:none;will-change:transform}
.screen-pointer-layer{position:absolute;inset:0;pointer-events:none;transform-origin:center center;will-change:transform;z-index:4}
.screen-pointer{position:absolute;width:18px;height:18px;border:2px solid #fff;background:#1689c7;border-radius:50%;box-shadow:0 0 0 5px #1689c744,0 1px 5px #000;transform:translate(-50%,-50%);display:none}
.screen-frame.expanded{display:block;position:fixed;inset:8px;width:auto;height:auto;max-height:none;aspect-ratio:auto;z-index:1000;border:1px solid #526a7a;box-shadow:0 0 0 9999px rgba(0,0,0,.92)}
.screen-collapse{display:none;position:fixed;top:calc(env(safe-area-inset-top) + 12px);right:calc(env(safe-area-inset-right) + 12px);z-index:1100;min-height:50px;padding:10px 16px;background:#a53b3b;font-weight:700;box-shadow:0 2px 14px rgba(0,0,0,.45)}
.screen-frame.expanded .screen-collapse{display:flex;align-items:center;justify-content:center}
#touchpad-open{width:100%;margin:8px 0;background:#087f70;font-weight:700}
.touchpad-layer{display:none;position:fixed;inset:0;z-index:2000;background:radial-gradient(ellipse at 50% 35%,#1d3b50,#08121b 75%);padding:calc(env(safe-area-inset-top) + 12px) calc(env(safe-area-inset-right) + 12px) calc(env(safe-area-inset-bottom) + 12px) calc(env(safe-area-inset-left) + 12px);flex-direction:column;gap:12px;overscroll-behavior:none}
.touchpad-layer.active{display:flex}
.touchpad-head{display:flex;align-items:center;justify-content:space-between;gap:12px}
.touchpad-head strong{font-size:16px;letter-spacing:.04em}
#touchpad-close{background:#a53b3b;min-height:44px;padding:8px 16px}
.touchpad-hint{text-align:center;color:#b8cad7;font-size:12px;line-height:1.45}
#touchpad-surface{position:relative;flex:1;min-height:220px;border:2px solid #3985a7;border-radius:18px;background:linear-gradient(145deg,#17364a,#0c1a27);box-shadow:inset 0 0 35px #0008;touch-action:none;user-select:none;-webkit-user-select:none;overflow:hidden}
#touchpad-surface:before{content:"";position:absolute;inset:12px;border:1px solid #ffffff18;border-radius:12px;pointer-events:none}
#touchpad-dot{position:absolute;width:24px;height:24px;border:2px solid #fff;background:#1689c7;border-radius:50%;box-shadow:0 0 0 6px #1689c744,0 2px 8px #000;transform:translate(-50%,-50%);left:50%;top:50%;opacity:.0;pointer-events:none}
#touchpad-surface.active #touchpad-dot{opacity:1}
.touchpad-foot{display:flex;justify-content:space-between;color:#91aebe;font-size:11px}
.voice-panel{margin:12px 0 16px;padding:12px;background:#172633;border:1px solid #40596b;border-radius:8px}
.voice-panel strong{display:block;margin-bottom:6px}
.voice-panel p{margin:4px 0 10px;color:#aebfca;font-size:12px;line-height:1.4}
.voice-row{display:grid;grid-template-columns:1fr auto;gap:7px}
.voice-panel input{min-width:0;width:100%;min-height:48px;border:1px solid #526a7a;border-radius:6px;background:#0c151d;color:#fff;padding:10px;font-size:15px}
.voice-row button{min-height:48px;padding:8px 14px;background:#087f70}
#voice-execute{width:100%;margin-top:8px;background:#176b9b}
#voice-status{min-height:20px;margin-top:8px;color:#b7c7d2;font-size:12px;line-height:1.4}
.text-panel{display:block;margin:12px 0 18px;padding:10px;background:#172633;border:1px solid #40596b;border-radius:7px}
.text-panel input{min-width:0;width:100%;min-height:52px;border:1px solid #526a7a;border-radius:7px;background:#0c151d;color:#fff;padding:10px 12px;font-size:16px}
#remote-text-status{font-size:11px;color:#9fb4c4;padding:7px 2px 0;min-height:24px}
#screen-status{font-size:11px;color:#9fb4c4;padding-top:7px}
.modebar{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:10px 0}
.modebar button{font-weight:700;background:#263b4b}
.modebar button.active{background:#087f70;outline:2px solid #35c8b0}
.mode-status{text-align:center;color:#b7c7d2;font-size:12px;margin:4px 0 8px}
#remote-diagnostics{width:100%;min-height:44px;margin:8px 0;background:#176b9b;font-size:13px}
#remote-diagnostics-result{white-space:pre-wrap;overflow-wrap:anywhere;text-align:left}
.cinema-pad{height:190px;border:2px solid #087f8c;border-radius:10px;background:linear-gradient(145deg,#12383b,#0c1721);touch-action:none;user-select:none;-webkit-user-select:none;position:relative;display:flex;align-items:center;justify-content:center;text-align:center;color:#b7c7d2;margin:8px 0 14px}
.cinema-pad small{display:block;font-size:12px}
.cinema-pad{border-color:#087f8c;background:linear-gradient(145deg,#12383b,#0c1721)}
.cinema-pad:after{content:"НАЗАД  ←     ПАУЗА     →  ВПЕРЁД";position:absolute;bottom:12px;font-size:10px;color:#8fbfc1;pointer-events:none}
#cinema-hint{font-size:11px;color:#9fb4c4;text-align:center;margin:0 0 12px}
#cinema-pad{display:none}
.dpad{display:grid;grid-template-columns:repeat(3,minmax(0,1fr));gap:8px;margin:14px 0 18px}
.dpad button{min-height:62px;font-size:22px;font-weight:700;background:#176b9b}
.dpad .ok{background:#087f70;font-size:17px}
.dpad span{display:block;min-height:62px}
.controls{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:10px;margin-top:10px}
.controls button{min-height:60px;font-size:15px;font-weight:600}
.controls .power{background:#a53b3b;grid-column:1/-1}
.controls .volume{background:#176b9b}
.controls .extra{background:#475a6b}
.install-tip{display:none}
/* Hidden native iOS switch for a short system haptic tick in supported Safari versions. */
.haptic-switch,.haptic-label{position:fixed;left:-100px;top:-100px;width:1px;height:1px;opacity:0;pointer-events:none}

@media(max-width:360px){body{padding:12px}.controls,.dpad{gap:7px}.controls button,.dpad button{font-size:14px;min-height:56px}}
</style><body>
<div style="padding:8px 0;text-align:center"><a href="/assistant?k=$token" style="display:inline-block;padding:10px 18px;border-radius:8px;background:#087f70;color:#fff;text-decoration:none;font-weight:700">Открыть ИИ-помощницу</a></div>
<div class="status" id="s">●</div>
<input class="haptic-switch" id="haptic-switch" type="checkbox" switch aria-hidden="true" tabindex="-1">
<label class="haptic-label" id="haptic-label" for="haptic-switch" aria-hidden="true"></label>
<div class="tabs"><button type="button" class="tab active" id="tab-remote">Пульт</button><button type="button" class="tab" id="tab-apps">Приложения</button><button type="button" class="tab" id="tab-files">Файлы</button><button type="button" class="tab" id="tab-apk">APK</button></div>
<section id="remote-panel">
<section class="screen-panel">
<button id="screen-toggle" class="off" type="button">Показать экран ТВ</button>
<div class="screen-toolbar">
<button id="screen-snapshot" type="button">Снимок</button>
<button id="zoom-out" type="button" aria-label="Уменьшить экран">−</button>
<button id="zoom-reset" type="button">100%</button>
<button id="zoom-in" type="button" aria-label="Увеличить экран">+</button>
<button id="screen-full" type="button">Во весь экран</button>
</div>
<div class="screen-frame" id="screen-frame">
<button id="screen-collapse" class="screen-collapse" type="button" aria-label="Выйти из полноэкранного режима">✕ Выйти</button>
<img id="screen" alt="Экран телевизора"><div class="screen-pointer-layer" id="screen-pointer-layer"><div class="screen-pointer" id="screen-pointer"></div></div>
</div>

</section>

<div class="modebar" aria-label="Режим управления">
<button type="button" id="mode-mouse" class="active">МЫШЬ</button>
<button type="button" id="mode-cinema">КИНО · ЖЕСТЫ</button>
</div>
<button id="touchpad-open" type="button">Открыть тачпад на весь экран</button>
<div class="touchpad-layer" id="touchpad-layer" aria-label="Тачпад телевизора">
 <div class="touchpad-head"><strong>RADIK · ТАЧПАД ТВ</strong><button id="touchpad-close" type="button">Готово ✕</button></div>
 <div class="touchpad-hint">Веди пальцем — курсор движется на телевизоре · касание — OK · удержание — перетаскивание · два пальца — прокрутка</div>
 <div id="touchpad-surface" role="application" aria-label="Поверхность тачпада"><div id="touchpad-dot"></div></div>
 <div class="touchpad-foot"><span>Указатель отображается на ТВ</span><span id="touchpad-status">Ожидание касания</span></div>
</div>
<div class="mode-status" id="mode-status">● Мышь · вычисления на iPhone</div>
<div class="mode-status" id="compute-status" style="color:#65b9ff">Safari Compute · касания и жесты рассчитываются на iPhone</div>
<div class="mode-status" id="protocol-status">Android TV Remote Protocol · TLS-сопряжение не настроено</div>
<button class="secondary-button" id="remote-diagnostics" type="button">Проверить управление на ТВ</button>
<pre class="mode-status" id="remote-diagnostics-result" aria-live="polite"></pre>
<div class="cinema-pad" id="cinema-pad" role="application" aria-label="Жесты управления фильмом">
<div><strong>УПРАВЛЕНИЕ ФИЛЬМОМ</strong><small>Свайп влево / вправо — перемотка</small><small>Двойное касание — пауза / ±10 секунд</small><small>Вертикальный свайп по краям — громкость</small></div>
</div>
<div id="cinema-hint">Автоматический режим включается при обнаружении воспроизведения в поддерживаемом видеоприложении.</div>

<section class="voice-panel" aria-label="Голосовое управление">
<strong>Голосовое управление</strong>
<p>Нажми микрофон и произнеси команду. Перед выполнением Radik покажет, что именно собирается сделать.</p>
<div class="voice-row">
<input id="voice-input" type="text" maxlength="160" autocomplete="off" placeholder="Например: открой YouTube">
<button id="voice-mic" type="button" aria-label="Распознать голос">🎙</button>
</div>
<button id="voice-execute" type="button" disabled>Выполнить команду</button>
<div id="voice-status" role="status" aria-live="polite">Готов к команде</div>
</section>
<section class="dpad" aria-label="Навигация телевизора">
<span></span><button type="button" aria-label="Вверх" onclick="send('UP')">▲</button><span></span>
<button type="button" aria-label="Влево" onclick="send('LEFT')">◀</button><button class="ok" type="button" onclick="send('OK')">OK</button><button type="button" aria-label="Вправо" onclick="send('RIGHT')">▶</button>
<span></span><button type="button" aria-label="Вниз" onclick="send('DOWN')">▼</button><span></span>
</section>
<div class="controls">
<button class="extra" type="button" onclick="send('BACK')">← Назад</button>
<button class="extra" type="button" onclick="send('HOME')">⌂ Домой</button>
<button class="volume" type="button" onclick="send('VOL_DOWN')">−</button>
<button class="volume" type="button" onclick="send('VOL_UP')">+</button>
<button class="extra" type="button" onclick="send('MUTE')">Звук</button>
<button class="extra" type="button" onclick="send('PLAY_PAUSE')">▶ / Ⅱ</button>
<button class="power" id="power" type="button" onclick="send('POWER')">⏻</button>
</div>
<section class="text-panel">
<input id="remote-text" type="text" maxlength="512" autocomplete="off" autocapitalize="sentences" enterkeyhint="done" placeholder="Вводи текст — он сразу появится на ТВ">
<div id="remote-text-status" aria-live="polite">Ожидание ввода · поле на ТВ должно быть в фокусе</div>
</section>
</section>
<section id="apps-panel">
<div class="manage-card">
<strong>Приложения телевизора</strong>
<p class="apk-note">Список как на экране ТВ. Избранное синхронизируется с плитками Radik.</p>
<div class="manage-actions"><button id="apps-favorites" type="button" class="active">Избранное</button><button id="apps-all" type="button">Все приложения</button></div>
<input id="apps-search" type="search" placeholder="Поиск приложения">
<div class="manage-actions"><button id="apps-refresh" type="button">Обновить список</button></div>
<div class="manage-list" id="apps-list"><div class="apk-note">Загружаю приложения…</div></div>
</div></section>
<section id="files-panel">
<div class="manage-card">
<strong>Файлы телевизора · только просмотр</strong>
<p class="apk-note">Можно просматривать доступные каталоги, включая системные. Изменение и удаление файлов пока отключены.</p>
<input id="files-path" type="text" value="/storage/emulated/0" autocapitalize="off" spellcheck="false">
<div class="manage-actions"><button id="files-go" type="button">Открыть путь</button><button id="files-up" type="button">↑ На уровень выше</button></div>
<div class="manage-list" id="files-list"><div class="apk-note">Открой каталог для просмотра.</div></div>
</div></section>
<section id="apk-panel">
<div class="apk-card">
<h3>Передача APK на телевизор</h3>
<p>Вставь прямую HTTPS-ссылку на APK. Телевизор скачает файл сам.</p>
<label for="apk-url">Ссылка на APK</label>
<input id="apk-url" type="url" inputmode="url" autocomplete="url" placeholder="https://example.com/app.apk">
<label for="apk-sha">SHA-256 (необязательно)</label>
<input id="apk-sha" type="text" autocapitalize="off" spellcheck="false" placeholder="64 символа для проверки">
<button type="button" id="apk-download">Скачать и проверить</button>
<div id="apk-result" role="status"></div>
<button type="button" id="apk-install" hidden>Установить на ТВ</button>
<p class="apk-note">Перед установкой проверь имя пакета и SHA-256. Android дополнительно покажет системное подтверждение установки.</p>
</div>
</section>
<script>
const token=new URLSearchParams(location.search).get('k');
const status=document.getElementById('s');
const screen=document.getElementById('screen');
const screenFrame=document.getElementById('screen-frame');
const screenToggle=document.getElementById('screen-toggle');
const powerButton=document.getElementById('power');
const zoomOut=document.getElementById('zoom-out');
const zoomIn=document.getElementById('zoom-in');
const zoomReset=document.getElementById('zoom-reset');
const screenFull=document.getElementById('screen-full');
const screenCollapse=document.getElementById('screen-collapse');
const screenSnapshot=document.getElementById('screen-snapshot');
let screenTimer=null,screenBusy=false,screenActive=false,tvSleeping=false,powerBusy=false;
let zoom=1,panX=0,panY=0;
let commandSequence=Math.max(Date.now()*1000,Number(localStorage.getItem('radiq-command-sequence')||0)+1);
function nextSequence(){
 commandSequence=Math.max(Date.now()*1000,commandSequence+1);
 localStorage.setItem('radiq-command-sequence',String(commandSequence));
 return commandSequence;
}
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
async function send(command){
 if(powerBusy || (tvSleeping && command!=='POWER'))return;
 hapticTick();
 const isPower=command==='POWER';
 if(isPower){powerBusy=true;tvSleeping=!tvSleeping;lockControls(tvSleeping);powerButton.disabled=true;}
 const sequence=nextSequence();
 try{
  const r=await fetch('/cmd?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({command,sequence})});
  const j=await r.json();
  if(isPower && !j.stale){tvSleeping=!!j.sleeping;lockControls(tvSleeping);}
  return !!j.ok;
 }catch(e){
  if(!isPower)status.textContent='Нет связи';
  return false;
 }finally{
  if(isPower){powerBusy=false;powerButton.disabled=false;}
 }
}
// Voice control runs on the iPhone in Safari; the TV receives only allow-listed actions.
const voiceInput=document.getElementById('voice-input');
const voiceMic=document.getElementById('voice-mic');
const voiceExecute=document.getElementById('voice-execute');
const voiceStatus=document.getElementById('voice-status');
let pendingVoiceAction=null,voiceAppsCache=null,voiceRecognition=null;
function normalizeVoice(value){
 return String(value||'').toLocaleLowerCase('ru-RU').replace(/ё/g,'е').replace(/[.,!?;:]/g,' ').replace(/\s+/g,' ').trim();
}
function setVoiceStatus(message){
 voiceStatus.textContent=message;
}
async function getVoiceApps(){
 if(voiceAppsCache)return voiceAppsCache;
 const response=await fetch('/apps?k='+encodeURIComponent(token),{cache:'no-store'});
 const data=await response.json();
 if(!response.ok||!data.ok)throw new Error(data.message||'Не удалось получить список приложений');
 voiceAppsCache=Array.isArray(data.apps)?data.apps:[];
 return voiceAppsCache;
}
async function resolveVoiceCommand(raw){
 const phrase=normalizeVoice(raw);
 if(!phrase)return null;
 if(/^(выключи|усыпи|переведи в сон|в режим сна|включи телевизор|разбуди телевизор|проснись)$/.test(phrase))
  return {kind:'key',command:'POWER',label:'Переключить телевизор в сон или пробудить'};
 if(/^(домой|на главный экран|открой главный экран)$/.test(phrase))
  return {kind:'key',command:'HOME',label:'Открыть главный экран'};
 if(/^(назад|вернись назад)$/.test(phrase))
  return {kind:'key',command:'BACK',label:'Назад'};
 if(/(поставь на паузу|пауза|приостанови|останови видео)$/.test(phrase))
  return {kind:'key',command:'PAUSE',label:'Пауза'};
 if(/(продолжи|возобнови|воспроизведи|сними с паузы)$/.test(phrase))
  return {kind:'key',command:'PLAY',label:'Продолжить воспроизведение'};
 if(/(выключи звук|отключи звук|без звука|заглуши)$/.test(phrase))
  return {kind:'mute',muted:true,label:'Выключить звук'};
 if(/(включи звук|верни звук|сними без звука)$/.test(phrase))
  return {kind:'mute',muted:false,label:'Включить звук'};
 if(/(громче|прибавь звук|увеличь громкость)$/.test(phrase))
  return {kind:'key',command:'VOL_UP',label:'Увеличить громкость на один шаг'};
 if(/(тише|убавь звук|уменьши громкость)$/.test(phrase))
  return {kind:'key',command:'VOL_DOWN',label:'Уменьшить громкость на один шаг'};
 const volumeMatch=phrase.match(/громкость(?: на)?\s*(\d{1,3})\s*(?:процент(?:ов|а)?|%)/);
 if(volumeMatch){
  const percent=Number(volumeMatch[1]);
  if(percent<0||percent>100)return null;
  return {kind:'volume',percent:percent,label:'Установить громкость '+percent+'%'};
 }
 if(/(следующее видео|следующая серия|следующий трек|следующее)$/.test(phrase))
  return {kind:'key',command:'NEXT',label:'Следующее видео или дорожка'};
 if(/(предыдущее видео|предыдущая серия|предыдущий трек|предыдущее)$/.test(phrase))
  return {kind:'key',command:'PREVIOUS',label:'Предыдущее видео или дорожка'};
 if(phrase.includes('назад')&&/(перемотай|перемотка|секунд|минут)/.test(phrase))
  return {kind:'key',command:'SEEK_BACK',label:'Перемотка назад · шаг зависит от плеера'};
 if(/(перемотай|перемотка|вперед)/.test(phrase))
  return {kind:'key',command:'SEEK_FORWARD',label:'Перемотка вперёд · шаг зависит от плеера'};
 const appMatch=phrase.match(/^(?:пожалуйста )?(?:радик )?(?:открой|запусти|включи)(?: приложение)?\s+(.+)$/);
 if(appMatch){
  const wanted=normalizeVoice(appMatch[1]);
  const aliases={'ютуб':'youtube','ю туб':'youtube','вк видео':'vk video','вк':'vk'};
  const target=aliases[wanted]||wanted;
  const apps=await getVoiceApps();
  const matches=apps.filter(app=>{
   const label=normalizeVoice(app.label),pkg=normalizeVoice(app.package);
   return label===target||label.includes(target)||target.includes(label)||pkg.includes(target.replace(/\s/g,''));
  });
  if(matches.length===1)return {kind:'app',packageName:matches[0].package,label:'Открыть '+matches[0].label};
  if(matches.length>1)throw new Error('Найдено несколько похожих приложений. Уточни название.');
  throw new Error('Такое приложение не найдено среди установленных на ТВ.');
 }
 return null;
}
async function prepareVoiceCommand(){
 pendingVoiceAction=null;voiceExecute.disabled=true;
 try{
  const action=await resolveVoiceCommand(voiceInput.value);
  if(!action){setVoiceStatus('Команда не распознана. Попробуй сказать короче и точнее.');return;}
  pendingVoiceAction=action;voiceExecute.disabled=false;
  setVoiceStatus('Распознано: '+action.label+'. Нажми «Выполнить команду».');
 }catch(error){setVoiceStatus(error.message||'Не удалось разобрать команду.');}
}
voiceInput.addEventListener('input',()=>{pendingVoiceAction=null;voiceExecute.disabled=true;});
voiceInput.addEventListener('change',prepareVoiceCommand);
voiceMic.addEventListener('click',()=>{
 const SpeechRecognition=window.SpeechRecognition||window.webkitSpeechRecognition;
 if(!SpeechRecognition){
  voiceInput.focus();
  setVoiceStatus('Распознавание Safari недоступно. Нажми микрофон диктовки на клавиатуре iPhone, затем «Выполнить команду».');
  return;
 }
 try{
  if(voiceRecognition){try{voiceRecognition.stop();}catch(e){}}
  voiceRecognition=new SpeechRecognition();
  voiceRecognition.lang='ru-RU';voiceRecognition.interimResults=false;voiceRecognition.maxAlternatives=3;
  voiceRecognition.onstart=()=>setVoiceStatus('Слушаю… говори команду');
  voiceRecognition.onresult=event=>{
   const result=event.results&&event.results[0]&&event.results[0][0];
   voiceInput.value=result?result.transcript:'';
   prepareVoiceCommand();
  };
  voiceRecognition.onerror=event=>{
   setVoiceStatus(event.error==='not-allowed'?'Разреши Safari доступ к микрофону.':'Не удалось распознать речь. Можно использовать диктовку клавиатуры iPhone.');
  };
  voiceRecognition.onend=()=>{if(!voiceInput.value)setVoiceStatus('Нажми микрофон и произнеси команду.');};
  voiceRecognition.start();
 }catch(error){voiceInput.focus();setVoiceStatus('Не удалось запустить микрофон. Используй диктовку клавиатуры iPhone.');}
});
voiceExecute.addEventListener('click',async()=>{
 const action=pendingVoiceAction;if(!action)return;
 voiceExecute.disabled=true;setVoiceStatus('Выполняю: '+action.label+'…');
 let ok=false;
 try{
  if(action.kind==='key')ok=await send(action.command);
  else if(action.kind==='app'){
   const response=await fetch('/apps/launch?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:action.packageName})});
   const data=await response.json();ok=!!data.ok;
  }else if(action.kind==='volume'){
   const response=await fetch('/volume/set?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({percent:action.percent})});
   const data=await response.json();ok=!!data.ok;
  }else if(action.kind==='mute'){
   const response=await fetch('/volume/mute?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({muted:action.muted})});
   const data=await response.json();ok=!!data.ok;
  }
  setVoiceStatus(ok?'Команда отправлена: '+action.label:'Телевизор не подтвердил выполнение команды. Проверь связь и возможности приложения.');
 }catch(error){setVoiceStatus('Ошибка связи с телевизором.');}
 pendingVoiceAction=null;
});
const mouseModeButton=document.getElementById('mode-mouse');
const cinemaModeButton=document.getElementById('mode-cinema');
const modeStatus=document.getElementById('mode-status');
const cinemaPad=document.getElementById('cinema-pad');
const screenPointerLayer=document.getElementById('screen-pointer-layer');
const screenPointer=document.getElementById('screen-pointer');
let controlMode='mouse',manualMode=false,autoPlayingCount=0;
let pointerX=640,pointerY=360,displayWidth=1280,displayHeight=720;
let touchStart=null,dragging=false,holdTimer=null;
let pendingClickTimer=null,pendingClickAt=0,pendingClickX=0,pendingClickY=0,doubleTapCandidate=false;
let lastTapAt=0,lastTapX=0,lastTapY=0; // cinema-mode double-tap gesture state
let screenPointers=new Map(),screenScrolling=false,screenScrollAxis=null,lastScreenScrollX=0,lastScreenScrollY=0,lastScreenScrollAt=0;
let screenMoveTimer=null,pendingScreenMove=null;
const touchpadLayer=document.getElementById('touchpad-layer');
const touchpadOpen=document.getElementById('touchpad-open');
const touchpadClose=document.getElementById('touchpad-close');
const touchpadSurface=document.getElementById('touchpad-surface');
const touchpadDot=document.getElementById('touchpad-dot');
const touchpadStatus=document.getElementById('touchpad-status');
let padPointers=new Map(),padStart=null,padHoldTimer=null,padDragging=false,padMoved=false,padScrollAxis=null,padLastScrollAt=0,padLastAverage=null,padLastTapAt=0;
let stateTimer=null,stateBusy=false;
const STATE_POLL_INTERVAL_MS=8000; // TV MediaSession inspection is deliberately infrequent; input logic stays on iPhone.
function openTouchpad(){
 if(screenTimer!==null)stopScreen();
 setControlMode('mouse',true);
 touchpadLayer.classList.add('active');
 touchpadSurface.classList.add('active');
 touchpadStatus.textContent='Подключение указателя…';
 const rect=touchpadSurface.getBoundingClientRect();
 touchpadDot.style.left=(rect.width/2)+'px';touchpadDot.style.top=(rect.height/2)+'px';
 sendPointer('move',pointerX,pointerY).then(ok=>{touchpadStatus.textContent=ok?'Указатель ТВ активен':'Ошибка указателя · проверь диагностику';});
}
function closeTouchpad(){
 if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
 if(padDragging)sendPointer('up',pointerX,pointerY);
 padPointers.clear();padStart=null;padDragging=false;padMoved=false;padScrollAxis=null;
 touchpadLayer.classList.remove('active');touchpadSurface.classList.remove('active');
}
touchpadOpen.addEventListener('click',openTouchpad);
touchpadClose.addEventListener('click',closeTouchpad);
function updateTouchpadDot(x,y){
 const rect=touchpadSurface.getBoundingClientRect();
 touchpadDot.style.left=Math.max(12,Math.min(rect.width-12,x-rect.left))+'px';
 touchpadDot.style.top=Math.max(12,Math.min(rect.height-12,y-rect.top))+'px';
}
function averagePadPosition(){
 const pts=Array.from(padPointers.values());
 return {x:pts.reduce((a,p)=>a+p.x,0)/pts.length,y:pts.reduce((a,p)=>a+p.y,0)/pts.length};
}
touchpadSurface.addEventListener('pointerdown',event=>{
 event.preventDefault();touchpadSurface.setPointerCapture(event.pointerId);
 padPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 updateTouchpadDot(event.clientX,event.clientY);
 if(padPointers.size>=2){
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  if(padDragging)sendPointer('up',pointerX,pointerY);
  padStart=null;padDragging=false;padScrollAxis=null;padLastAverage=averagePadPosition();padLastScrollAt=0;
  touchpadStatus.textContent='Прокрутка';
  return;
 }
 padStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY};
 padMoved=false;padDragging=false;
 padHoldTimer=setTimeout(()=>{
  if(padStart&&!padMoved&&padPointers.size===1){
   padDragging=true;sendPointer('down',pointerX,pointerY);touchpadStatus.textContent='Удержание';
  }
 },430);
});
touchpadSurface.addEventListener('pointermove',event=>{
 if(!padPointers.has(event.pointerId))return;
 const prev=padPointers.get(event.pointerId);
 padPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 updateTouchpadDot(event.clientX,event.clientY);
 if(padPointers.size>=2){
  const avg=averagePadPosition();
  if(padLastAverage){
   const dx=avg.x-padLastAverage.x,dy=avg.y-padLastAverage.y;
   if(padScrollAxis===null&&Math.max(Math.abs(dx),Math.abs(dy))>8)padScrollAxis=Math.abs(dx)>Math.abs(dy)?'horizontal':'vertical';
   if(Date.now()-padLastScrollAt>85&&((padScrollAxis==='vertical'&&Math.abs(dy)>12)||(padScrollAxis==='horizontal'&&Math.abs(dx)>12))){
    sendPointer(padScrollAxis==='vertical'?(dy<0?'scrollDown':'scrollUp'):(dx<0?'scrollRight':'scrollLeft'),pointerX,pointerY);
    padLastAverage=avg;padLastScrollAt=Date.now();
   }
  }
  return;
 }
 if(!padStart)return;
 const total=Math.abs(event.clientX-padStart.x)+Math.abs(event.clientY-padStart.y);
 if(total>5){
  padMoved=true;
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  if(padDragging)return;
  const rect=touchpadSurface.getBoundingClientRect();
  const scaleX=displayWidth/Math.max(1,rect.width)*1.25;
  const scaleY=displayHeight/Math.max(1,rect.height)*1.25;
  pointerX=Math.max(0,Math.min(displayWidth-1,Math.round(pointerX+(event.clientX-prev.x)*scaleX)));
  pointerY=Math.max(0,Math.min(displayHeight-1,Math.round(pointerY+(event.clientY-prev.y)*scaleY)));
  queuePointerMove();touchpadStatus.textContent='Курсор движется на ТВ';
 }
 padStart.lastX=event.clientX;padStart.lastY=event.clientY;
});
async function finishTouchpadPointer(event){
 padPointers.delete(event.pointerId);
 if(padPointers.size>=2){padLastAverage=averagePadPosition();return;}
 if(padStart){
  if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
  await flushPointerMove();
  if(padDragging){await sendPointer('up',pointerX,pointerY);touchpadStatus.textContent='Готово';}
  else if(!padMoved){
   if(Date.now()-padLastTapAt<300){await sendPointer('click',pointerX,pointerY);padLastTapAt=0;touchpadStatus.textContent='Двойное нажатие';}
   else{await sendPointer('click',pointerX,pointerY);padLastTapAt=Date.now();touchpadStatus.textContent='Нажатие OK';}
  }else touchpadStatus.textContent='Курсор ТВ перемещён';
 }
 padStart=null;padDragging=false;padMoved=false;padScrollAxis=null;padLastAverage=null;
}
touchpadSurface.addEventListener('pointerup',finishTouchpadPointer);
touchpadSurface.addEventListener('pointercancel',async event=>{
 padPointers.delete(event.pointerId);
 if(padHoldTimer){clearTimeout(padHoldTimer);padHoldTimer=null;}
 if(padDragging)await sendPointer('up',pointerX,pointerY);
 padStart=null;padDragging=false;padMoved=false;padScrollAxis=null;padLastAverage=null;
});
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
async function sendPointer(action,x,y){
 try{
  const response=await fetch('/pointer?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({action,x:Math.round(x),y:Math.round(y)})
  });
  const result=await response.json();
  if(!result.ok)status.textContent='Указатель ТВ: '+(result.error||'событие отклонено');
  return !!result.ok;
 }catch(e){status.textContent='Нет связи с телевизором';return false;}
}
let pointerMoveTimer=null,pendingPointerMove=null;
function queuePointerMove(){
 pendingPointerMove={x:pointerX,y:pointerY};
 if(pointerMoveTimer!==null)return;
 pointerMoveTimer=setTimeout(async()=>{
  pointerMoveTimer=null;
  const point=pendingPointerMove;pendingPointerMove=null;
  if(point&&controlMode==='mouse')await sendPointer('move',point.x,point.y);
 },40);
}
async function flushPointerMove(){
 if(pointerMoveTimer!==null){clearTimeout(pointerMoveTimer);pointerMoveTimer=null;}
 const point=pendingPointerMove;pendingPointerMove=null;
 if(point&&controlMode==='mouse')await sendPointer('move',point.x,point.y);
}
function updateScreenPointer(){
 const nw=screen.naturalWidth,nh=screen.naturalHeight,fw=screenFrame.clientWidth,fh=screenFrame.clientHeight;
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
 if(!point||!screen.naturalWidth||!screen.naturalHeight)return null;
 return {x:Math.round(point.x*displayWidth/screen.naturalWidth),y:Math.round(point.y*displayHeight/screen.naturalHeight)};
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
 },35);
}
async function flushScreenPointerMove(){
 if(screenMoveTimer!==null){clearTimeout(screenMoveTimer);screenMoveTimer=null;}
 const point=pendingScreenMove;pendingScreenMove=null;
 if(point)await sendPointer('move',point.x,point.y);
}
function queueScreenSingleClick(){
 cancelPendingSingleClick();
 pendingClickAt=Date.now();pendingClickX=touchStart?.x??pendingClickX;pendingClickY=touchStart?.y??pendingClickY;
 pendingClickTimer=setTimeout(()=>{pendingClickTimer=null;sendPointer('click',pointerX,pointerY);},260);
}
async function sendScreenDoubleClick(){
 cancelPendingSingleClick();
 await sendPointer('click',pointerX,pointerY);
 await sendPointer('click',pointerX,pointerY);
}
screenFrame.addEventListener('pointerdown',event=>{
 if(controlMode!=='mouse'||!screenActive||event.target===screenCollapse)return;
 event.preventDefault();
 screenFrame.setPointerCapture(event.pointerId);
 screenPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(screenPointers.size>=2){
  if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
  if(dragging)sendPointer('up',pointerX,pointerY);
  touchStart=null;dragging=false;screenScrolling=true;screenScrollAxis=null;
  const average=averageScreenPosition();
  lastScreenScrollX=average.x;lastScreenScrollY=average.y;lastScreenScrollAt=0;
  doubleTapCandidate=false;
  return;
 }
 const canDoubleTap=pendingClickTimer!==null&&Date.now()-pendingClickAt<=280&&Math.hypot(event.clientX-pendingClickX,event.clientY-pendingClickY)<=44;
 doubleTapCandidate=canDoubleTap;
 if(canDoubleTap)cancelPendingSingleClick();
 moveScreenPointer(event.clientX,event.clientY);
 touchStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY,moved:false};
 dragging=false;
 holdTimer=setTimeout(()=>{
  if(touchStart&&!touchStart.moved){
   if(doubleTapCandidate){doubleTapCandidate=false;sendPointer('click',pointerX,pointerY);}
   dragging=true;sendPointer('down',pointerX,pointerY);
  }
 },420);
});
screenFrame.addEventListener('pointermove',event=>{
 if(!screenPointers.has(event.pointerId)||controlMode!=='mouse')return;
 screenPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(screenScrolling&&screenPointers.size>=2){
  const average=averageScreenPosition(),dx=average.x-lastScreenScrollX,dy=average.y-lastScreenScrollY;
  if(screenScrollAxis===null&&Math.max(Math.abs(dx),Math.abs(dy))>12)screenScrollAxis=Math.abs(dx)>Math.abs(dy)?'horizontal':'vertical';
  if(Date.now()-lastScreenScrollAt>=85){
   if(screenScrollAxis==='vertical'&&Math.abs(dy)>=18){
    sendPointer(dy<0?'scrollDown':'scrollUp',pointerX,pointerY);lastScreenScrollY=average.y;lastScreenScrollAt=Date.now();
   }else if(screenScrollAxis==='horizontal'&&Math.abs(dx)>=18){
    sendPointer(dx<0?'scrollLeft':'scrollRight',pointerX,pointerY);lastScreenScrollX=average.x;lastScreenScrollAt=Date.now();
   }
  }
  return;
 }
 if(!touchStart)return;
 const dx=event.clientX-touchStart.lastX,dy=event.clientY-touchStart.lastY;
 if(Math.abs(event.clientX-touchStart.x)+Math.abs(event.clientY-touchStart.y)>5){
  touchStart.moved=true;
  if(doubleTapCandidate){doubleTapCandidate=false;sendPointer('click',pointerX,pointerY);}
  if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 }
 if(touchStart.moved){
  moveScreenPointer(event.clientX,event.clientY);
  queueScreenPointerMove();
 }
 touchStart.lastX=event.clientX;touchStart.lastY=event.clientY;
});
async function finishScreenPointer(event){
 screenPointers.delete(event.pointerId);
 if(screenScrolling){
  if(screenPointers.size<2){screenScrolling=false;screenScrollAxis=null;screenPointers.clear();}
  touchStart=null;return;
 }
 if(!touchStart)return;
 if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 await flushScreenPointerMove();
 if(dragging)await sendPointer('up',pointerX,pointerY);
 else if(!touchStart.moved){
  if(doubleTapCandidate){doubleTapCandidate=false;await sendScreenDoubleClick();}
  else queueScreenSingleClick();
 }
 touchStart=null;dragging=false;
}
screenFrame.addEventListener('pointerup',finishScreenPointer);
screenFrame.addEventListener('pointercancel',event=>{
 screenPointers.delete(event.pointerId);
 if(holdTimer){clearTimeout(holdTimer);holdTimer=null;}
 if(dragging)sendPointer('up',pointerX,pointerY);
 if(doubleTapCandidate){doubleTapCandidate=false;sendPointer('click',pointerX,pointerY);}
 touchStart=null;dragging=false;screenScrolling=false;screenScrollAxis=null;screenPointers.clear();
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
  displayWidth=data.width||displayWidth;displayHeight=data.height||displayHeight;
  if(!pointerDot.style.display)updatePointerDot();
  if(data.autoCinema){autoPlayingCount=Math.min(3,autoPlayingCount+1);}else{autoPlayingCount=Math.max(0,autoPlayingCount-1);}
  if(!manualMode){
   if(autoPlayingCount>=2&&controlMode!=='cinema')setControlMode('cinema',false);
   if(autoPlayingCount===0&&controlMode!=='mouse')setControlMode('mouse',false);
  }
  if(data.foregroundPackage)document.getElementById('cinema-hint').textContent='Активно: '+data.foregroundPackage+(data.autoCinema?' · воспроизведение обнаружено':' · ожидание видео');
 }catch(e){
  document.getElementById('cinema-hint').textContent='Автоопределение недоступно · режимы можно переключать вручную';
 }finally{stateBusy=false;}
}
startStatePolling();
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')startStatePolling();else stopStatePolling();});
function applyZoom(){
 zoom=Math.max(1,Math.min(4,zoom));
 if(zoom===1){panX=0;panY=0;}
 const maxX=screenFrame.clientWidth*(zoom-1)/2;
 const maxY=screenFrame.clientHeight*(zoom-1)/2;
 panX=Math.max(-maxX,Math.min(maxX,panX));
 panY=Math.max(-maxY,Math.min(maxY,panY));
 screen.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
 screenPointerLayer.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
 zoomReset.textContent=Math.round(zoom*100)+'%';
}
function setZoom(next){zoom=next;applyZoom();}
zoomIn.addEventListener('click',()=>setZoom(zoom+0.25));
zoomOut.addEventListener('click',()=>setZoom(zoom-0.25));
zoomReset.addEventListener('click',()=>setZoom(1));
async function takeSnapshot(){
 if(screenTimer!==null)stopScreen();
 screenFrame.style.display='block';
 screenToggle.textContent='Запустить LIVE';
 screenToggle.classList.add('off');
 screenBusy=true;
 screen.onload=()=>{screenBusy=false;status.textContent='Снимок экрана ТВ получен';updateScreenPointer();};
 screen.onerror=()=>{screenBusy=false;status.textContent='Не удалось получить снимок экрана';};
 screen.src='/screen?k='+encodeURIComponent(token)+'&t='+Date.now();
}
screenSnapshot.addEventListener('click',takeSnapshot);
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
const remoteTextField=document.getElementById('remote-text');
const remoteTextStatus=document.getElementById('remote-text-status');
let textSyncSequence=Date.now()*1000;
let textSyncTimer=null,textSyncPending=null,textSyncBusy=false,textComposing=false;
function queueRemoteTextSync(){
 if(textComposing)return;
 textSyncPending={
  text:remoteTextField.value,
  selectionStart:remoteTextField.selectionStart??remoteTextField.value.length,
  selectionEnd:remoteTextField.selectionEnd??remoteTextField.value.length,
  sequence:++textSyncSequence
 };
 if(textSyncTimer!==null)clearTimeout(textSyncTimer);
 textSyncTimer=setTimeout(flushRemoteTextSync,65);
}
async function flushRemoteTextSync(){
 if(textSyncBusy||!textSyncPending)return;
 const payload=textSyncPending;textSyncPending=null;textSyncBusy=true;
 try{
  const response=await fetch('/text/sync?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify(payload),cache:'no-store'
  });
  const result=await response.json();
  if(!result.ok)throw new Error(result.message||'Поле ТВ недоступно');
  if(!textSyncPending)remoteTextStatus.textContent='● Синхронизировано с телевизором';
 }catch(error){
  remoteTextStatus.textContent='Нет синхронизации · проверь фокус поля на ТВ';
  remoteTextStatus.style.color='#ffb020';
 }finally{
  textSyncBusy=false;
  if(textSyncPending)flushRemoteTextSync();
  else remoteTextStatus.style.color='#9fb4c4';
 }
}
remoteTextField.addEventListener('input',queueRemoteTextSync);
remoteTextField.addEventListener('compositionstart',()=>{textComposing=true;});
remoteTextField.addEventListener('compositionend',()=>{textComposing=false;queueRemoteTextSync();});
remoteTextField.addEventListener('blur',()=>{if(textSyncTimer!==null){clearTimeout(textSyncTimer);textSyncTimer=null;}flushRemoteTextSync();});
function requestScreen(){
 if(!screenActive||screenBusy)return;
 screenBusy=true;
 // Load the screenshot directly into the visible image: the previous Image() probe
 // downloaded every frame twice and increased both latency and Wi-Fi traffic.
 screen.onload=()=>{
  screenBusy=false;
  updateScreenPointer();
  if(screenActive)screenTimer=setTimeout(requestScreen,100);
 };
 screen.onerror=()=>{
  screenBusy=false;
  if(screenActive)screenTimer=setTimeout(requestScreen,400);
 };
 screen.src='/screen?k='+encodeURIComponent(token)+'&t='+Date.now();
}
function stopScreen(){
 screenActive=false;
 if(screenTimer!==null){clearTimeout(screenTimer);screenTimer=null;}
 screenBusy=false;screen.onload=null;screen.onerror=null;screen.removeAttribute('src');screenFrame.style.display='none';screenPointer.style.display='none';screenPointers.clear();screenScrolling=false;screenScrollAxis=null;touchStart=null;dragging=false;cancelPendingSingleClick();if(screenMoveTimer!==null){clearTimeout(screenMoveTimer);screenMoveTimer=null;}pendingScreenMove=null;
 collapseScreen();
 screenToggle.textContent='Показать экран ТВ';screenToggle.classList.add('off');
 setZoom(1);
}
function startScreen(){
 screenActive=true;
 screenFrame.style.display='block';screenToggle.textContent='Скрыть экран';screenToggle.classList.remove('off');
 requestScreen();
}
screenToggle.addEventListener('click',()=>{if(screenTimer===null)startScreen();else stopScreen();});
function sourcePoint(clientX,clientY){
 const rect=screenFrame.getBoundingClientRect();
 const fw=screenFrame.clientWidth,fh=screenFrame.clientHeight;
 const nw=screen.naturalWidth,nh=screen.naturalHeight;
 if(!nw||!nh||!fw||!fh)return null;
 const fit=Math.min(fw/nw,fh/nh);
 const imageW=nw*fit,imageH=nh*fit;
 const localX=(clientX-rect.left-fw/2-panX)/zoom+fw/2;
 const localY=(clientY-rect.top-fh/2-panY)/zoom+fh/2;
 const x=Math.round((localX-(fw-imageW)/2)/fit);
 const y=Math.round((localY-(fh-imageH)/2)/fit);
 if(x<0||y<0||x>=nw||y>=nh)return null;
 return {x,y};
}
const tabNames=['remote','apps','files','apk'];
function selectTab(name){
 if(name!=='remote'&&screenTimer!==null)stopScreen();
 tabNames.forEach(tab=>{
  document.getElementById(tab+'-panel').style.display=tab===name?'block':'none';
  document.getElementById('tab-'+tab).classList.toggle('active',tab===name);
 });
 if(name==='apps')loadApps();
 if(name==='files')loadFiles(document.getElementById('files-path').value||'/storage/emulated/0');
}
tabNames.forEach(name=>document.getElementById('tab-'+name).addEventListener('click',()=>selectTab(name)));

let remoteApps=[],appsView='favorites';
async function loadApps(){
 const list=document.getElementById('apps-list');
 list.textContent='Загружаю список…';
 try{
  const response=await fetch('/apps?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();
  if(!data.ok)throw new Error(data.message||'Ошибка списка');
  remoteApps=data.apps||[];
  renderApps(remoteApps);
 }catch(error){list.textContent='Не удалось получить список приложений.';}
}
function renderApps(apps){
 const list=document.getElementById('apps-list'),filter=document.getElementById('apps-search').value.trim().toLowerCase();
 list.replaceChildren();
 const filtered=apps.filter(app=>(appsView==='all'||app.favorite)&&(app.label+' '+app.package).toLowerCase().includes(filter));
 if(!filtered.length){list.textContent=appsView==='favorites'?'Избранных приложений пока нет. Добавь их кнопкой ☆.':'Ничего не найдено.';return;}
 filtered.forEach(app=>{
  const row=document.createElement('div');row.className='manage-row';
  const meta=document.createElement('div');meta.className='meta';
  const title=document.createElement('strong');title.textContent=(app.favorite?'★ ':'')+(app.label||app.package);
  const detail=document.createElement('small');detail.textContent=app.package+(app.system?' · системное':' · пользовательское');
  meta.append(title,detail);row.append(meta);
  const favorite=document.createElement('button');favorite.textContent=app.favorite?'★':'☆';favorite.title='Избранное';
  favorite.addEventListener('click',()=>setAppFavorite(app,!app.favorite));row.append(favorite);
  const launch=document.createElement('button');launch.textContent='Открыть';launch.disabled=!app.launchable||!app.enabled;
  launch.addEventListener('click',()=>launchApp(app));row.append(launch);list.append(row);
 });
}
async function setAppFavorite(app,favorite){
 try{
  const response=await fetch('/apps/favorite?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:app.package,favorite})});
  const result=await response.json();if(!result.ok)throw new Error('favorite');
  app.favorite=favorite;renderApps(remoteApps);
 }catch(error){status.textContent='Не удалось изменить избранное';}
}
async function launchApp(app){
 try{
  const response=await fetch('/apps/launch?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:app.package})});
  const result=await response.json();status.textContent=result.message||'Запрос отправлен';
 }catch(error){status.textContent='Не удалось запустить приложение';}
}
document.getElementById('apps-refresh').addEventListener('click',loadApps);
document.getElementById('apps-search').addEventListener('input',()=>renderApps(remoteApps));
document.getElementById('apps-favorites').addEventListener('click',()=>{appsView='favorites';document.getElementById('apps-favorites').classList.add('active');document.getElementById('apps-all').classList.remove('active');renderApps(remoteApps);});
document.getElementById('apps-all').addEventListener('click',()=>{appsView='all';document.getElementById('apps-all').classList.add('active');document.getElementById('apps-favorites').classList.remove('active');renderApps(remoteApps);});

async function loadFiles(path){
 const list=document.getElementById('files-list'),field=document.getElementById('files-path');
 list.textContent='Читаю каталог…';
 try{
  const response=await fetch('/files?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(path),{cache:'no-store'});
  const data=await response.json();
  if(!data.ok)throw new Error(data.message||'Каталог недоступен');
  field.value=data.path;
  list.replaceChildren();
  const entries=data.entries||[];
  entries.sort((a,b)=>(a.directory===b.directory?0:a.directory?-1:1)||a.name.localeCompare(b.name,'ru'));
  if(data.path!=='/'){
   const parent=document.createElement('button');parent.textContent='↑ ..';parent.addEventListener('click',()=>loadFiles(data.parent));list.append(parent);
  }
  if(!entries.length){list.textContent='Каталог пуст.';return;}
  entries.forEach(entry=>{
   const row=document.createElement('div');row.className='manage-row';
   const meta=document.createElement('div');meta.className='meta';
   const title=document.createElement('strong');title.textContent=(entry.directory?'📁 ':'📄 ')+entry.name;
   const detail=document.createElement('small');detail.textContent=entry.directory?'Папка':(Number(entry.size||0).toLocaleString('ru-RU')+' байт');
   meta.append(title,detail);row.append(meta);
   if(entry.directory){
    const open=document.createElement('button');open.textContent='Открыть';
    open.addEventListener('click',()=>loadFiles((data.path==='/'?'':data.path)+'/'+entry.name));row.append(open);
   }else{
    const download=document.createElement('button');download.textContent='Скачать';download.disabled=Number(entry.size||0)>5242880;
    download.addEventListener('click',()=>{location.href='/file?k='+encodeURIComponent(token)+'&path='+encodeURIComponent((data.path==='/'?'':data.path)+'/'+entry.name);});
    row.append(download);
   }
   list.append(row);
  });
 }catch(error){list.textContent='Каталог недоступен. Проверь root и путь.';}
}
document.getElementById('files-go').addEventListener('click',()=>loadFiles(document.getElementById('files-path').value.trim()));
document.getElementById('files-path').addEventListener('keydown',event=>{if(event.key==='Enter')loadFiles(event.currentTarget.value.trim());});
document.getElementById('files-up').addEventListener('click',()=>{
 const path=document.getElementById('files-path').value||'/';
 loadFiles(path==='/'?'/':path.substring(0,path.lastIndexOf('/'))||'/');
});
const apkUrl=document.getElementById('apk-url');
const apkSha=document.getElementById('apk-sha');
const apkResult=document.getElementById('apk-result');
const apkDownload=document.getElementById('apk-download');
const apkInstall=document.getElementById('apk-install');
apkDownload.addEventListener('click',async()=>{
 const url=apkUrl.value.trim();
 if(!url){apkResult.textContent='Вставь ссылку на APK.';return;}
 let normalizedUrl;
 try{normalizedUrl=new URL(url).href;}catch(e){apkResult.textContent='Некорректная ссылка.';return;}
 apkDownload.disabled=true;apkInstall.hidden=true;apkResult.textContent='Телевизор скачивает и проверяет APK…';
 try{
  const response=await fetch('/apk/download?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({url:normalizedUrl,sha256:apkSha.value.trim()})
  });
  const result=await response.json();
  if(!result.ok){apkResult.textContent='Отклонено: '+(result.message||'ошибка загрузки');return;}
  const size=(result.size/1024/1024).toFixed(2)+' МБ';
  apkResult.textContent='Файл: '+result.file+'\nРазмер: '+size+'\nПакет: '+result.packageName+'\nSHA-256: '+result.sha256+'\nСертификат: '+result.signerSha256+'\n'+result.message;
  apkInstall.hidden=!result.installAllowed;
  if(!result.installAllowed)apkResult.textContent+='\nУстановка поверх установленного приложения заблокирована из-за несовпадения подписи.';
 }catch(error){apkResult.textContent='Ошибка связи с телевизором.';}
 finally{apkDownload.disabled=false;}
});
apkInstall.addEventListener('click',async()=>{
 apkInstall.disabled=true;apkResult.textContent+='\nОткрываю системный установщик…';
 try{
  const response=await fetch('/apk/install?k='+encodeURIComponent(token),{method:'POST'});
  const result=await response.json();
  apkResult.textContent+='\n'+(result.message||'Запрос передан телевизору.');
 }catch(error){apkResult.textContent+='\nНе удалось связаться с телевизором.';}
 finally{apkInstall.disabled=false;}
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
  status.textContent='● Пульт подключён';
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
  el.textContent='Android TV Remote Protocol (экспериментально): '+data.message;
  el.style.color=data.sessionPort?'#55d8c8':'#9fb4c4';
 }catch(error){el.textContent='Android TV Remote Protocol: проверка недоступна';}
}
checkProtocol();
const diagnosticsButton=document.getElementById('remote-diagnostics');
const diagnosticsResult=document.getElementById('remote-diagnostics-result');
diagnosticsButton.addEventListener('click',async()=>{
 diagnosticsButton.disabled=true;
 diagnosticsResult.textContent='Проверяю root, ADB Remote и системный указатель на телевизоре…';
 try{
  const response=await fetch('/diagnostics?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();
  const lines=[
   'Root: '+(data.root?'OK':'НЕТ')+(data.rootUid?' ('+data.rootUid+')':''),
   'Экран: '+(data.displayWidth&&data.displayHeight?data.displayWidth+'×'+data.displayHeight:'не определён'),
   'ADB Remote InputServer: '+(data.adbInputReady?'READY':'ОШИБКА'),
   data.adbInputError?'ADB: '+data.adbInputError:'',
   'Системный указатель: '+(data.systemPointerReady?'READY':'ОШИБКА'),
   data.systemPointerError?'Указатель: '+data.systemPointerError:'',
   'Android TV Remote session: '+(data.androidTvRemoteSessionPort?'порт открыт':'порт закрыт'),
   'Android TV Remote pairing: '+(data.androidTvRemotePairingPort?'порт открыт':'порт закрыт'),
   'Сопряжение протокола: не подтверждено',
   data.note||''
  ].filter(Boolean);
  diagnosticsResult.textContent=lines.join('\\n');
  diagnosticsResult.style.color=data.ok?'#21c77a':'#ffb020';
 }catch(error){
  diagnosticsResult.textContent='Не удалось выполнить диагностику. Проверь подключение к ТВ.';
  diagnosticsResult.style.color='#ffb020';
 }finally{diagnosticsButton.disabled=false;}
});
healthTimer=setInterval(checkConnection,15000);
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')checkConnection();});
window.addEventListener('pageshow',checkConnection);
window.addEventListener('pagehide',()=>{
 screenActive=false;
 if(screenTimer!==null)clearTimeout(screenTimer);
 screenTimer=null;
 if(healthTimer!==null)clearInterval(healthTimer);
 healthTimer=null;
 stopStatePolling();
});
</script></body></html>
""".trimIndent()

    override fun onDestroy() {
        serverReady = false
        serverUrl = ""
        try { serverSocket?.close() } catch (_: Exception) { }
        worker?.interrupt()
        synchronized(mouseInjectorLock) { stopMouseInjectorLocked() }
        synchronized(adbInputLock) { stopAdbInputServerLocked() }
        mainHandler.removeCallbacks(releaseWakeLocksTask)
        mainHandler.removeCallbacks(serviceWatchdog)
        releaseRemoteWakeLocks()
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
        private val SERVER_PORT = if (BuildConfig.APPLICATION_ID.endsWith(".assistantdev")) 8766 else 8765
        private const val WATCHDOG_INTERVAL_MS = 15_000L
        private val keyEvents = mapOf(
            "UP" to "19", "DOWN" to "20", "LEFT" to "21", "RIGHT" to "22",
            "OK" to "23", "BACK" to "4", "HOME" to "3", "MENU" to "82",
            "VOL_UP" to "24", "VOL_DOWN" to "25", "MUTE" to "164",
            "PLAY_PAUSE" to "85", "PLAY" to "126", "PAUSE" to "127",
            "NEXT" to "87", "PREVIOUS" to "88",
            "SEEK_BACK" to "89", "SEEK_FORWARD" to "90", "POWER" to "POWER"
        )
    }
}
