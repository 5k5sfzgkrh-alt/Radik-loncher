package com.lighttv.launcher

import com.radik.assistant.AssistantIntent
import com.radik.assistant.AssistantIntentParser
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.AudioPlaybackConfiguration
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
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
import android.net.wifi.WifiManager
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
    @Volatile private var pendingAssistantSpeech: String? = null
    @Volatile private var assistantTtsEnginePackage: String = ""
    @Volatile private var otherAudioPlaybackActive = true
    @Volatile private var assistantSpeechInProgress = false
    private var assistantTtsEngineCandidates: List<String> = emptyList()
    private var assistantTtsEngineAttempt = 0
    private var audioPlaybackMonitorRegistered = false
    private val assistantAudioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val busy = hasOtherActivePlayback(configs.orEmpty())
            otherAudioPlaybackActive = busy
            if (busy) {
                mainHandler.post {
                    // Never let an assistant utterance overlap audio that started afterwards.
                    assistantSpeechInProgress = false
                    try { assistantTts?.stop() } catch (_: Exception) { }
                    pendingAssistantSpeech = null
                }
            }
        }
    }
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
    private var displayPowerReceiverRegistered = false
    private val displayPowerReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    remoteSleeping = true
                    acquireRemoteWakeLocks()
                }
                Intent.ACTION_SCREEN_ON -> {
                    remoteSleeping = false
                    releaseRemoteWakeLocks()
                }
            }
        }
    }
    private val serviceWatchdog = object : Runnable {
        override fun run() {
            if (worker?.isAlive != true) startServerIfNeeded()
            when (readWakefulness()) {
                false -> {
                    remoteSleeping = true
                    if (cpuWakeLock?.isHeld != true || wifiWakeLock?.isHeld != true) acquireRemoteWakeLocks()
                }
                true -> {
                    if (remoteSleeping) remoteSleeping = false
                    if (cpuWakeLock?.isHeld == true || wifiWakeLock?.isHeld == true) releaseRemoteWakeLocks()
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
        registerAudioPlaybackMonitor()
        initializeAssistantSpeech()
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
        // Hold CPU/Wi-Fi only during standby; the awake TV needs no extra wake locks.
        if (readWakefulness() == false) {
            remoteSleeping = true
            acquireRemoteWakeLocks()
        }
        mainHandler.removeCallbacks(serviceWatchdog)
        mainHandler.postDelayed(serviceWatchdog, WATCHDOG_INTERVAL_MS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startServerIfNeeded()
        if (readWakefulness() == false) {
            remoteSleeping = true
            acquireRemoteWakeLocks()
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

    private fun serverPort(): Int = if (packageName.endsWith(".assisdev")) 8766 else SERVER_PORT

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
            if (method == "GET" && path == "/manifest.webmanifest") {
                val manifest = """{"id":"/?k=$token","name":"Radik Control","short_name":"Radik","start_url":"/?k=$token","scope":"/","display":"standalone","background_color":"#101820","theme_color":"#101820"}"""
                respond(client, 200, "application/manifest+json; charset=utf-8", manifest)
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
            if (method == "GET" && path == "/apps/state") {
                respond(client, 200, "application/json; charset=utf-8", readAppFavoriteState().toString())
                return
            }
            if (method == "POST" && path == "/apps/launch") {
                val payload = readJsonBody(reader, headers, 512)
                val packageName = payload?.optString("package").orEmpty()
                val activityName = payload?.optString("activity").orEmpty()
                val launchCategory = payload?.optString("category").orEmpty()
                val ok = launchInstalledApp(packageName, activityName, launchCategory)
                val result = JSONObject().put("ok", ok).put("message", if (ok) "Приложение запускается" else "Не удалось запустить приложение")
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/apps/favorite") {
                val payload = readJsonBody(reader, headers, 1024) ?: JSONObject()
                val packageName = payload.optString("package")
                val favorite = payload.optBoolean("favorite")
                val result = setAppFavorite(packageName, favorite)
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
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
            if (method == "POST" && path == "/files/op") {
                val payload = readJsonBody(reader, headers, 16_384) ?: JSONObject()
                val result = if (payload.optString("op") == "batch") performBatchFileOperation(payload)
                    else performFileOperation(payload)
                respond(client, if (result.optBoolean("ok")) 200 else 400, "application/json; charset=utf-8", result.toString())
                return
            }
            if (method == "POST" && path == "/files/upload") {
                val payload = readJsonBody(reader, headers, 96_000)
                val result = if (payload != null) uploadFileChunk(payload) else JSONObject().put("ok", false).put("message", "Некорректный блок файла")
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
            else -> keyEvents[command]?.let { executeKey(it) } ?: false
        }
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
        if (remoteSleeping || readWakefulness() == false) {
            // Wake only with KEYCODE_WAKEUP. Never send KEYCODE_POWER: it is a toggle
            // and could put an already-awake TV back to sleep or trigger vendor power-off.
            if (cpuWakeLock?.isHeld != true || wifiWakeLock?.isHeld != true) acquireRemoteWakeLocks()
            val woke = wakeTelevision()
            if (woke) {
                remoteSleeping = false
                releaseRemoteWakeLocks()
            } else {
                remoteSleeping = true
            }
            return woke
        }

        // Android KEYCODE_SLEEP requests standby without issuing a power-toggle.
        mainHandler.removeCallbacks(releaseWakeLocksTask)
        acquireRemoteWakeLocks()
        remoteSleeping = true
        val requested = runInputCommand(listOf("keyevent", "223")) // KEYCODE_SLEEP
        val slept = requested && waitUntilNonInteractive(4_000L)
        if (!slept) {
            remoteSleeping = false
            releaseRemoteWakeLocks()
        }
        return slept
    }

    /** Wake only through Android's dedicated wake key; do not use the POWER toggle. */
    private fun wakeTelevision(): Boolean {
        runInputCommand(listOf("keyevent", "224")) // KEYCODE_WAKEUP
        return waitUntilInteractive(5_000L)
    }

    private fun waitUntilInteractive(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (readWakefulness() == true) return true
            try { Thread.sleep(100L) } catch (_: InterruptedException) { return false }
        }
        return readWakefulness() == true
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
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(displayPowerReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(displayPowerReceiver, filter)
            }
            displayPowerReceiverRegistered = true
        } catch (_: Exception) { }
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


    /**
     * Monitor active output streams. If Android cannot report playback state, fail closed:
     * Safari still receives the text reply, but the TV remains silent.
     */
    private fun registerAudioPlaybackMonitor() {
        try {
            val manager = getSystemService(AudioManager::class.java) ?: return
            manager.registerAudioPlaybackCallback(assistantAudioPlaybackCallback, mainHandler)
            audioPlaybackMonitorRegistered = true
            otherAudioPlaybackActive = hasOtherActivePlayback(manager.activePlaybackConfigurations)
        } catch (_: Exception) {
            otherAudioPlaybackActive = true
        }
    }

    private fun hasOtherActivePlayback(configs: List<AudioPlaybackConfiguration>): Boolean {
        return try {
            val ownSpeechActive = assistantSpeechInProgress
            // getActivePlaybackConfigurations() contains active players only. The public
            // AudioPlaybackConfiguration API exposes attributes, not player/session state.
            configs.any { config ->
                val usage = config.audioAttributes.usage
                !(ownSpeechActive && usage == AudioAttributes.USAGE_ASSISTANT)
            }
        } catch (_: Exception) {
            true
        }
    }

    /** Try RHVoice first when installed, then Android's configured default engine and other engines. */
    private fun initializeAssistantSpeech() {
        try {
            val services = packageManager.queryIntentServices(
                Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
                PackageManager.MATCH_ALL
            ).mapNotNull { it.serviceInfo?.packageName }.distinct()
            val rhvoice = services.filter { it.contains("rhvoice", ignoreCase = true) }
            val others = services.filterNot { it.contains("rhvoice", ignoreCase = true) }
            assistantTtsEngineCandidates = (rhvoice + listOf("__android_default__") + others).distinct()
            assistantTtsEngineAttempt = 0
            initializeNextAssistantTtsEngine()
        } catch (_: Exception) {
            assistantTtsReady = false
            assistantTtsEngineCandidates = listOf("__android_default__")
            assistantTtsEngineAttempt = 0
            initializeNextAssistantTtsEngine()
        }
    }

    private fun initializeNextAssistantTtsEngine() {
        if (assistantTtsEngineAttempt >= assistantTtsEngineCandidates.size) {
            assistantTtsReady = false
            assistantTtsEnginePackage = ""
            return
        }
        val enginePackage = assistantTtsEngineCandidates[assistantTtsEngineAttempt++]
        try {
            // The TTS init callback may run before its constructor returns. Post it to the
            // service handler so the instance reference is assigned before it is inspected.
            val holder = arrayOfNulls<TextToSpeech>(1)
            val listener = TextToSpeech.OnInitListener { status ->
                mainHandler.post init@{
                    val tts = holder[0] ?: return@init
                    if (assistantTts !== tts) return@init
                    if (status != TextToSpeech.SUCCESS) {
                        try { tts.shutdown() } catch (_: Exception) { }
                        assistantTts = null
                        assistantTtsReady = false
                        initializeNextAssistantTtsEngine()
                        return@init
                    }
                    val languageResult = try { tts.setLanguage(Locale("ru", "RU")) }
                        catch (_: Exception) { TextToSpeech.LANG_NOT_SUPPORTED }
                    if (languageResult < TextToSpeech.LANG_AVAILABLE) {
                        try { tts.shutdown() } catch (_: Exception) { }
                        assistantTts = null
                        assistantTtsReady = false
                        initializeNextAssistantTtsEngine()
                        return@init
                    }
                    try {
                        tts.setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build()
                        )
                        val russianVoices = tts.voices.orEmpty().filter { it.locale.language == "ru" }
                        val preferredVoice = russianVoices.firstOrNull { voice ->
                            val metadata = (voice.name + " " + voice.features.orEmpty().joinToString(" "))
                                .lowercase(Locale.ROOT)
                            listOf("male", "masculine", "man", "муж", "alexander", "aleksandr", "александр")
                                .any { marker -> metadata.contains(marker) }
                        }
                        if (preferredVoice != null) tts.voice = preferredVoice
                        tts.setPitch(0.88f)
                        tts.setSpeechRate(1.04f)
                        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                            override fun onStart(utteranceId: String?) {
                                assistantSpeechInProgress = true
                            }
                            override fun onDone(utteranceId: String?) {
                                assistantSpeechInProgress = false
                            }
                            override fun onError(utteranceId: String?) {
                                assistantSpeechInProgress = false
                            }
                        })
                        assistantTtsReady = true
                        assistantTtsEnginePackage = enginePackage
                        pendingAssistantSpeech?.let { speakAssistantResponse(it) }
                    } catch (_: Exception) {
                        try { tts.shutdown() } catch (_: Exception) { }
                        assistantTts = null
                        assistantTtsReady = false
                        initializeNextAssistantTtsEngine()
                    }
                }
            }
            val created = if (enginePackage == "__android_default__") {
                TextToSpeech(applicationContext, listener)
            } else {
                TextToSpeech(applicationContext, listener, enginePackage)
            }
            holder[0] = created
            assistantTts = created
        } catch (_: Exception) {
            assistantTts = null
            assistantTtsReady = false
            initializeNextAssistantTtsEngine()
        }
    }

    /** Do not request focus or duck media: speak only while every other output stream is idle. */
    private fun speakAssistantResponse(rawText: String) {
        val text = rawText.replace(Regex("https?://\\S+"), "").trim().take(700)
        if (text.isBlank()) return
        mainHandler.post {
            if (isOtherAudioCurrentlyActive()) {
                pendingAssistantSpeech = null
                return@post
            }
            if (!assistantTtsReady) {
                pendingAssistantSpeech = text
                return@post
            }
            try {
                val tts = assistantTts ?: run {
                    pendingAssistantSpeech = null
                    return@post
                }
                // Re-check immediately before speaking to close the race with a newly started video.
                if (isOtherAudioCurrentlyActive()) {
                    pendingAssistantSpeech = null
                    return@post
                }
                pendingAssistantSpeech = null
                assistantSpeechInProgress = true
                val result = tts.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    "assis-" + System.currentTimeMillis()
                )
                if (result != TextToSpeech.SUCCESS) {
                    assistantSpeechInProgress = false
                    pendingAssistantSpeech = null
                }
            } catch (_: Exception) {
                assistantSpeechInProgress = false
                pendingAssistantSpeech = null
            }
        }
    }

    private fun isOtherAudioCurrentlyActive(): Boolean {
        return try {
            val manager = getSystemService(AudioManager::class.java) ?: return true
            val active = manager.activePlaybackConfigurations
            val busy = hasOtherActivePlayback(active)
            otherAudioPlaybackActive = busy
            busy
        } catch (_: Exception) {
            otherAudioPlaybackActive = true
            true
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

    /** The Safari app catalog mirrors MainActivity.loadLaunchableApps() and the shared favorites. */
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
                packageManager.queryIntentActivities(query, android.content.pm.PackageManager.MATCH_ALL).forEach activityLoop@{ info ->
                    val activity = info.activityInfo
                    val pkg = activity.packageName
                    if (pkg == packageName || !activity.enabled || !activity.exported ||
                        !activity.applicationInfo.enabled || found.containsKey(pkg)) return@activityLoop
                    val label = try { info.loadLabel(packageManager).toString() } catch (_: Exception) { pkg }
                    val system = (activity.applicationInfo.flags and
                        (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
                    found[pkg] = JSONObject()
                        .put("label", label)
                        .put("package", pkg)
                        .put("system", system)
                        .put("enabled", true)
                        .put("launchable", true)
                        .put("activity", activity.name)
                        .put("category", if (query.hasCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)) Intent.CATEGORY_LEANBACK_LAUNCHER else Intent.CATEGORY_LAUNCHER)
                        .put("favorite", prefs.getBoolean("fav_$pkg", false))
                        .put("hidden", prefs.getBoolean("hidden_$pkg", false))
                        .put("icon", drawableAsBase64(info.loadIcon(packageManager)))
                }
            }
            val fileManagerKey = "${this.packageName}.FileManagerActivity"
            found[fileManagerKey] = JSONObject()
                .put("label", "Проводник Радик")
                .put("package", fileManagerKey)
                .put("system", false)
                .put("enabled", true)
                .put("launchable", true)
                .put("activity", FileManagerActivity::class.java.name)
                .put("category", Intent.CATEGORY_LEANBACK_LAUNCHER)
                .put("favorite", prefs.getBoolean("fav_$fileManagerKey", false))
                .put("hidden", prefs.getBoolean("hidden_$fileManagerKey", false))
                .put("icon", drawableAsBase64(getDrawable(R.drawable.ic_file_manager)))
            found.values.sortedBy { it.optString("label").lowercase(Locale("ru")) }.forEach { entries.put(it) }
            JSONObject().put("ok", true).put("apps", entries)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("message", error.message ?: "Не удалось получить список приложений")
                .put("apps", entries)
        }
    }

    private fun drawableAsBase64(drawable: android.graphics.drawable.Drawable?): String {
        if (drawable == null) return ""
        return try {
            val bitmap = android.graphics.Bitmap.createBitmap(96, 96, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, 96, 96)
            drawable.draw(canvas)
            val output = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
            Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP)
        } catch (_: Exception) { "" }
    }

    private fun readAppFavoriteState(): JSONObject {
        val prefs = getSharedPreferences("radik_launcher", MODE_PRIVATE)
        val favorites = org.json.JSONArray()
        val hidden = org.json.JSONArray()
        prefs.all.keys.sorted().forEach { key ->
            when {
                key.startsWith("fav_") && prefs.getBoolean(key, false) -> favorites.put(key.removePrefix("fav_"))
                key.startsWith("hidden_") && prefs.getBoolean(key, false) -> hidden.put(key.removePrefix("hidden_"))
            }
        }
        return JSONObject().put("ok", true).put("favorites", favorites).put("hidden", hidden)
    }

    private fun isLaunchablePackage(pkg: String): Boolean {
        if (pkg == "${this.packageName}.FileManagerActivity") return true
        val queries = listOf(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        )
        return queries.any { query ->
            packageManager.queryIntentActivities(query, android.content.pm.PackageManager.MATCH_ALL).any { info ->
                info.activityInfo.packageName == pkg && info.activityInfo.enabled &&
                    info.activityInfo.exported && info.activityInfo.applicationInfo.enabled
            }
        }
    }

    private fun setAppFavorite(packageName: String, favorite: Boolean): JSONObject {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) {
            return JSONObject().put("ok", false).put("message", "Некорректное приложение")
        }
        return try {
            val known = isLaunchablePackage(packageName)
            if (!known) return JSONObject().put("ok", false).put("message", "Приложение не найдено")
            getSharedPreferences("radik_launcher", MODE_PRIVATE)
                .edit().putBoolean("fav_$packageName", favorite).commit()
            JSONObject().put("ok", true).put("favorite", favorite).put("package", packageName)
                .put("message", if (favorite) "Добавлено в избранное" else "Удалено из избранного")
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("message", error.message ?: "Не удалось обновить избранное")
        }
    }

    private fun launchInstalledApp(packageName: String, activityName: String = "", category: String = ""): Boolean {
        if (!packageName.matches(Regex("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+"))) return false
        return try {
            if (packageName == "${this.packageName}.FileManagerActivity") {
                startActivity(Intent(this, FileManagerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            }
            val intent = if (activityName.isBlank()) {
                packageManager.getLeanbackLaunchIntentForPackage(packageName)
                    ?: packageManager.getLaunchIntentForPackage(packageName) ?: return false
            } else {
                if (!activityName.startsWith(packageName + ".") && activityName != packageName) return false
                if (category != Intent.CATEGORY_LEANBACK_LAUNCHER && category != Intent.CATEGORY_LAUNCHER) return false
                Intent(Intent.ACTION_MAIN).addCategory(category).setClassName(packageName, activityName)
            }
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

    /** Accepts sequential Base64 chunks from Safari and writes only inside shared user storage. */
    private fun uploadFileChunk(payload: JSONObject): JSONObject {
        val storageRoot = "/storage/emulated/0"
        val directory = payload.optString("path")
        val name = payload.optString("name")
        val uploadId = payload.optString("uploadId")
        val offset = payload.optLong("offset", -1L)
        val totalBytes = payload.optLong("totalBytes", -1L)
        val encoded = payload.optString("data")
        val isFinal = payload.optBoolean("final")
        if (directory.length !in (storageRoot.length + 1)..512 || !directory.startsWith(storageRoot + "/") ||
            directory.split("/").drop(1).any { it == ".." || it.isEmpty() } || directory.any { it.isISOControl() }) {
            return JSONObject().put("ok", false).put("message", "Загрузка разрешена только во внутреннюю память")
        }
        if (name.isBlank() || name.length > 120 || name == "." || name == ".." ||
            name.any { it == '/' || it == '\\' || it.isISOControl() }) {
            return JSONObject().put("ok", false).put("message", "Недопустимое имя файла")
        }
        if (!uploadId.matches(Regex("[A-Za-z0-9_-]{16,64}")) || offset < 0L || totalBytes !in 1L..104857600L ||
            offset >= totalBytes || encoded.length !in 4..90_000 || !encoded.matches(Regex("[A-Za-z0-9+/]*={0,2}"))) {
            return JSONObject().put("ok", false).put("message", "Некорректные данные загрузки")
        }
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) {
            return JSONObject().put("ok", false).put("message", "Повреждённый блок файла")
        }
        if (bytes.isEmpty() || bytes.size > 65_536 || offset + bytes.size > totalBytes ||
            isFinal != (offset + bytes.size == totalBytes)) {
            return JSONObject().put("ok", false).put("message", "Неверный размер блока")
        }
        fun quote(value: String) = value.replace("'", "'\\''")
        val root = quote(storageRoot)
        val dir = quote(directory)
        val targetName = quote(name)
        val tempName = ".radik-upload-$uploadId.part"
        val data = encoded
        val expectedSize = offset + bytes.size
        val initialize = if (offset == 0L) "[ ! -e \"\$tmp\" ] || exit 27; : > \"\$tmp\"; " else "[ -f \"\$tmp\" ] || exit 28; "
        val finish = if (isFinal) "[ \"\$actual\" = '$totalBytes' ] || exit 32; mv -- \"\$tmp\" \"\$target\"" else "[ \"\$actual\" -lt '$totalBytes' ]"
        val script = "root=\$(readlink -f -- '$root') || exit 20; " +
            "dir=\$(readlink -f -- '$dir') || exit 21; " +
            "case \"\$dir/\" in \"\$root/\"*) ;; *) exit 22;; esac; " +
            "[ -d \"\$dir\" ] || exit 23; " +
            "tmp=\"\$dir/$tempName\"; target=\"\$dir/$targetName\"; " +
            "[ ! -L \"\$tmp\" ] && [ ! -e \"\$target\" ] || exit 24; " +
            "current=\$(stat -c '%s' \"\$tmp\" 2>/dev/null || echo 0); " +
            "[ \"\$current\" = '$offset' ] || exit 26; " +
            initialize +
            "printf '%s' '$data' | base64 -d >> \"\$tmp\" || exit 29; " +
            "actual=\$(stat -c '%s' \"\$tmp\") || exit 30; " +
            "[ \"\$actual\" = '$expectedSize' ] || exit 31; " + finish
        val ok = runRootShellCapture(script, 1024) != null
        return JSONObject().put("ok", ok).put("complete", ok && isFinal)
            .put("received", expectedSize).put("message", if (ok && isFinal) "Файл добавлен: $name" else if (ok) "Блок принят" else "Не удалось сохранить файл. Проверьте папку и свободное место")
    }
    /**
     * Mutations are intentionally restricted to user shared storage. System/vendor,
     * app-private and mount roots remain browse/download-only from Safari.
     */
    private fun performFileOperation(payload: JSONObject): JSONObject {
        val op = payload.optString("op")
        val source = payload.optString("path")
        val destination = payload.optString("destination")
        val name = payload.optString("name")
        val storageRoot = "/storage/emulated/0"

        fun valid(path: String): Boolean =
            path.length in 2..512 && path.startsWith(storageRoot + "/") &&
                !path.split("/").drop(1).any { it == ".." || it.isEmpty() } &&
                path.none { it.isISOControl() }

        fun validName(value: String): Boolean =
            value.isNotBlank() && value.length <= 120 &&
                value != "." && value != ".." &&
                value.none { it == '/' || it == '\\' || it.isISOControl() }

        fun quote(value: String): String = value.replace("'", "'\\''")
        val rootQuoted = quote(storageRoot)
        val sourceQuoted = quote(source)

        // Resolve canonical parent paths before every mutation. This blocks writes
        // through a symlinked directory that points outside shared storage.
        fun guardedScript(action: String): String =
            "root=\$(readlink -f -- '$rootQuoted') || exit 20; " +
                "parent=\$(readlink -f -- \"\$(dirname -- '$sourceQuoted')\") || exit 21; " +
                "case \"\$parent/\" in \"\$root/\"*) ;; *) exit 22;; esac; " +
                action

        if (op == "mkdir") {
            val parentOk = source == storageRoot || valid(source)
            if (!parentOk || !validName(name))
                return JSONObject().put("ok", false).put("message", "Недопустимое имя или путь")
            val parent = quote(source)
            val child = quote(name)
            val script =
                "root=\$(readlink -f -- '$rootQuoted') || exit 20; " +
                "parent=\$(readlink -f -- '$parent') || exit 21; " +
                "[ -d \"\$parent\" ] || exit 22; " +
                "case \"\$parent/\" in \"\$root/\"*) ;; *) exit 23;; esac; " +
                "child='$child'; mkdir -- \"\$parent/\$child\""
            val ok = runRootShellCapture(script, 1024) != null
            return JSONObject().put("ok", ok).put("message", if (ok) "Папка создана" else "Не удалось создать папку")
        }

        if (!valid(source) || source == storageRoot)
            return JSONObject().put("ok", false).put("message", "Операция запрещена для этого пути")
        if (op !in setOf("rename", "move", "copy", "delete"))
            return JSONObject().put("ok", false).put("message", "Неизвестная операция")
        if (op == "rename" && !validName(name))
            return JSONObject().put("ok", false).put("message", "Недопустимое имя")
        if (op in setOf("move", "copy") && destination != storageRoot && !valid(destination))
            return JSONObject().put("ok", false).put("message", "Недопустимая папка назначения")

        val script = when (op) {
            "delete" -> guardedScript(
                "[ ! -L '$sourceQuoted' ] && [ -e '$sourceQuoted' ] && " +
                    "rm -rf -- \"\$parent/\$(basename -- '$sourceQuoted')\""
            )
            "rename" -> {
                val newName = quote(name)
                guardedScript(
                    "[ ! -L '$sourceQuoted' ] && [ -e '$sourceQuoted' ] && " +
                        "newName='$newName'; [ ! -e \"\$parent/\$newName\" ] && " +
                        "mv -- \"\$parent/\$(basename -- '$sourceQuoted')\" \"\$parent/\$newName\""
                )
            }
            "move", "copy" -> {
                val destinationQuoted = quote(destination)
                "root=\$(readlink -f -- '$rootQuoted') || exit 20; " +
                    "sourceParent=\$(readlink -f -- \"\$(dirname -- '$sourceQuoted')\") || exit 21; " +
                    "destDir=\$(readlink -f -- '$destinationQuoted') || exit 22; " +
                    "case \"\$sourceParent/\" in \"\$root/\"*) ;; *) exit 23;; esac; " +
                    "case \"\$destDir/\" in \"\$root/\"*) ;; *) exit 24;; esac; " +
                    "[ -d \"\$destDir\" ] && [ ! -L '$sourceQuoted' ] && [ -e '$sourceQuoted' ] || exit 25; " +
                    "sourceReal=\"\$sourceParent/\$(basename -- '$sourceQuoted')\"; " +
                    "case \"\$destDir/\" in \"\$sourceReal/\"*) exit 27;; esac; " +
                    "target=\"\$destDir/\$(basename -- '$sourceQuoted')\"; [ ! -e \"\$target\" ] || exit 26; " +
                    if (op == "copy") "cp -a -- '$sourceQuoted' \"\$target\"" else "mv -- '$sourceQuoted' \"\$target\""
            }
            else -> return JSONObject().put("ok", false).put("message", "Неизвестная операция")
        }
        val ok = runRootShellCapture(script, 1024) != null
        val message = when {
            ok && op == "delete" -> "Удалено"
            ok && op == "rename" -> "Переименовано"
            ok && op == "move" -> "Перемещено"
            ok && op == "copy" -> "Скопировано"
            else -> "Операция не выполнена: проверь путь, назначение и права"
        }
        return JSONObject().put("ok", ok).put("message", message)
    }

    /**
     * Bounded batch operation. Every path is passed through the same single-item
     * validation and symlink guards before any filesystem mutation.
     */
    private fun performBatchFileOperation(payload: JSONObject): JSONObject {
        val action = payload.optString("action")
        if (action !in setOf("delete", "copy", "move"))
            return JSONObject().put("ok", false).put("message", "Групповая операция не поддерживается")
        val paths = payload.optJSONArray("paths") ?: org.json.JSONArray()
        if (paths.length() !in 1..50)
            return JSONObject().put("ok", false).put("message", "Выбери от 1 до 50 объектов")
        val destination = payload.optString("destination")
        val results = org.json.JSONArray()
        var succeeded = 0
        for (index in 0 until paths.length()) {
            val itemPath = paths.optString(index)
            val result = performFileOperation(JSONObject().put("op", action).put("path", itemPath).put("destination", destination))
            val ok = result.optBoolean("ok")
            if (ok) succeeded++
            results.put(JSONObject().put("path", itemPath).put("ok", ok).put("message", result.optString("message")))
        }
        val total = paths.length()
        val verb = when (action) { "delete" -> "Удалено"; "copy" -> "Скопировано"; else -> "Перемещено" }
        return JSONObject().put("ok", succeeded == total).put("succeeded", succeeded).put("total", total)
            .put("results", results).put("message", "$verb: $succeeded из $total")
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
            val response = adbInputResponses?.poll(40, TimeUnit.MILLISECONDS)
            if (response != null && response.startsWith("ERR")) {
                lastAdbInputError = response.take(200)
                false
            } else if (lastAdbInputError.isNotBlank()) {
                lastAdbInputError = ""
                false
            } else adbInputProcess?.isAlive == true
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
.tabs a.tab{display:flex;align-items:center;justify-content:center;text-decoration:none;color:#fff}
#apps-panel,#files-panel{display:none}\n.manage-card{background:#172633;border:1px solid #40596b;border-radius:7px;padding:12px;margin:10px 0}\n.manage-card input{width:100%;min-height:46px;border:1px solid #526a7a;border-radius:5px;background:#0c151d;color:#fff;padding:10px;font-size:14px}\n.manage-list{display:grid;gap:7px;margin-top:10px}\n.manage-row{display:flex;align-items:center;justify-content:space-between;gap:8px;background:#0c151d;border:1px solid #304858;border-radius:5px;padding:9px;min-height:52px}\n.manage-row .meta{min-width:0;overflow-wrap:anywhere;font-size:13px}\n.manage-row small{display:block;color:#9fb4c4;font-size:10px;margin-top:3px}\n.manage-row button{min-height:40px;padding:7px 10px;font-size:12px;flex-shrink:0}
.apps-switch{display:grid;grid-template-columns:1fr 1fr;gap:7px;margin:12px 0 8px}
.apps-switch button{min-height:44px;background:#263b4b}
.apps-switch button.active{background:#087f70}
.app-entry{display:flex;align-items:center;gap:10px;background:#0c151d;border:1px solid #304858;border-radius:8px;padding:9px;min-height:66px}
.app-entry .app-icon{width:42px;height:42px;object-fit:contain;flex:0 0 42px;border-radius:8px}
.app-entry .meta{flex:1;min-width:0;overflow-wrap:anywhere}
.app-entry .meta strong{font-size:13px}
.app-entry .meta small{display:block;color:#9fb4c4;font-size:10px;margin-top:3px}
.app-entry .app-favorite{min-width:42px;width:42px;padding:4px;background:#263b4b;font-size:20px}
.app-entry .app-favorite.is-favorite{color:#ffd45a;background:#3c3521}
.app-entry .app-launch{min-width:66px;padding:6px 9px}
.apps-count{font-size:11px;color:#9fb4c4;margin:4px 2px}\n.manage-actions{display:grid;grid-template-columns:1fr 1fr;gap:7px;margin-top:8px}\n.manage-actions button{min-height:44px}
.files-toolbar{display:flex;flex-wrap:wrap;gap:7px;margin:10px 0}
.files-toolbar button{min-height:42px;padding:8px 12px}
.files-toolbar .primary{background:#087f70}
.files-toolbar .danger{background:#963e43}
.files-pathbar{display:flex;align-items:center;gap:8px;padding:10px 12px;border:1px solid #40596b;border-radius:8px;background:#0c151d;overflow-wrap:anywhere;font-size:12px;color:#c5d5df}
.files-selection{display:none;align-items:center;gap:7px;flex-wrap:wrap;padding:10px;margin:10px 0;background:#163447;border:1px solid #287b91;border-radius:9px}
.files-selection.visible{display:flex}
.files-selection strong{margin-right:auto}
.file-row{display:grid;grid-template-columns:30px minmax(0,1fr) auto;align-items:center;gap:8px;background:#0c151d;border:1px solid #304858;border-radius:8px;padding:9px;min-height:58px}
.file-row.selected{border-color:#28a9b5;background:#102633}
.file-check{width:22px;height:22px;accent-color:#13a89b}
.file-main{min-width:0;background:transparent!important;text-align:left!important;padding:4px!important;white-space:normal;overflow-wrap:anywhere}
.file-main strong{display:block;font-size:13px}
.file-main small{display:block;color:#9fb4c4;font-size:10px;margin-top:3px}
.file-row .file-more{min-width:42px;min-height:42px;font-size:20px;padding:4px}
.files-dialog{position:fixed;inset:0;z-index:2000;background:#000b;display:flex;align-items:flex-end;justify-content:center;padding:12px}
.files-dialog[hidden]{display:none}
.files-dialog-card{width:min(100%,520px);max-height:85dvh;overflow:auto;background:#172633;border:1px solid #526a7a;border-radius:16px;padding:16px;box-shadow:0 12px 40px #0009}
.files-dialog-card h3{margin:0 0 12px}
.files-dialog-body{display:grid;gap:8px}
.files-dialog-body button,.files-dialog-body input{min-height:46px}
.files-dialog-body input{width:100%;border:1px solid #526a7a;border-radius:7px;background:#0c151d;color:#fff;padding:10px}
.files-dialog-actions{display:flex;gap:8px;margin-top:14px}
.files-dialog-actions button{flex:1;min-height:46px}
.files-dialog-actions .confirm{background:#087f70}
.files-dialog-actions .cancel{background:#405465}
.files-dialog-list{display:grid;gap:6px;max-height:42dvh;overflow:auto}
.files-dialog-list button{text-align:left;background:#0c151d;border:1px solid #40596b}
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
.text-panel{display:grid;grid-template-columns:minmax(0,1fr) auto;gap:8px;margin:12px 0 18px;padding:10px;background:#172633;border:1px solid #40596b;border-radius:7px}
.text-panel input{min-width:0;width:100%;min-height:52px;border:1px solid #526a7a;border-radius:7px;background:#0c151d;color:#fff;padding:10px 12px;font-size:16px}
.text-panel button{min-width:104px;background:#087f70;font-weight:700}
#screen-status{font-size:11px;color:#9fb4c4;padding-top:7px}
.modebar{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:10px 0}
.modebar button{font-weight:700;background:#263b4b}
.modebar button.active{background:#087f70;outline:2px solid #35c8b0}
.mode-status{text-align:center;color:#b7c7d2;font-size:12px;margin:4px 0 8px}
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
<div class="status" id="s">● <a href="/assistant?k=$token" style="color:#66d7e8">Ассист</a></div>
<input class="haptic-switch" id="haptic-switch" type="checkbox" switch aria-hidden="true" tabindex="-1">
<label class="haptic-label" id="haptic-label" for="haptic-switch" aria-hidden="true"></label>
<div class="tabs"><button type="button" class="tab active" id="tab-remote">Пульт</button><button type="button" class="tab" id="tab-apps">Приложения</button><button type="button" class="tab" id="tab-files">Файлы</button><a class="tab" href="/assistant?k=$token">Ассист</a></div>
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
<button class="extra" type="button" onclick="send('BACK')">← Назад</button>
<button class="extra" type="button" onclick="send('HOME')">⌂ Домой</button>
<button class="volume" type="button" onclick="send('VOL_DOWN')">−</button>
<button class="volume" type="button" onclick="send('VOL_UP')">+</button>
<button class="extra" type="button" onclick="send('MUTE')">Звук</button>
<button class="extra" type="button" onclick="send('PLAY_PAUSE')">▶ / Ⅱ</button>
<button class="power" id="power" type="button" onclick="send('POWER')">⏻</button>
</div>
<section class="text-panel">
<input id="remote-text" type="text" maxlength="512" autocomplete="off" autocapitalize="sentences" enterkeyhint="send" placeholder="Текст на телевизор">
<button id="remote-text-send" type="button">Отправить</button>
</section>
</section>
<section id="apps-panel">
<div class="manage-card">
<strong>Приложения Radik</strong>
<p class="apk-note">Избранное синхронизируется с главным экраном телевизора. Изменения сохраняются в общих настройках лаунчера.</p>
<div class="apps-switch">
<button id="apps-view-favorites" class="active" type="button">★ Избранное</button>
<button id="apps-view-all" type="button">Все приложения</button>
</div>
<input id="apps-search" type="search" placeholder="Поиск приложения">
<div class="manage-actions"><button id="apps-refresh" type="button">Обновить</button></div>
<div id="apps-count" class="apps-count"></div>
<div class="manage-list" id="apps-list"><div class="apk-note">Загружаю приложения…</div></div>
</div></section>
<section id="files-panel">
<div class="manage-card">
<strong>Проводник телевизора</strong>
<p class="apk-note">Выбирай объекты касанием. Групповые действия доступны после выбора нескольких файлов или папок. Системные каталоги — только для чтения.</p>
<div class="files-pathbar"><span>📁</span><strong id="files-path-label">Внутренняя память</strong></div>
<div class="files-toolbar">
<button id="files-up" type="button">↑ Назад</button>
<button id="files-mkdir" class="primary" type="button">＋ Папка</button>
<button id="files-add" type="button">＋ Добавить файлы</button>
<button id="files-select-all" type="button">Выбрать всё</button>
<input id="files-upload-input" type="file" multiple hidden>
</div>
<div id="files-upload-status" class="apk-note" role="status"></div>
<div id="files-selection" class="files-selection">
<strong id="files-selected-count">Выбрано: 0</strong>
<button id="files-bulk-move" type="button">Переместить</button>
<button id="files-bulk-copy" type="button">Копировать</button>
<button id="files-bulk-delete" class="danger" type="button">Удалить</button>
<button id="files-clear-selection" type="button">Снять</button>
</div>
<div class="manage-list" id="files-list"><div class="apk-note">Открываю внутреннюю память…</div></div>
</div>
</section>
<div id="files-dialog" class="files-dialog" hidden>
<div class="files-dialog-card" role="dialog" aria-modal="true" aria-labelledby="files-dialog-title">
<h3 id="files-dialog-title">Действие с файлом</h3>
<div id="files-dialog-body" class="files-dialog-body"></div>
<div class="files-dialog-actions">
<button id="files-dialog-cancel" class="cancel" type="button">Отмена</button>
<button id="files-dialog-confirm" class="confirm" type="button">Готово</button>
</div>
</div>
</div>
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
const mouseModeButton=document.getElementById('mode-mouse');
const cinemaModeButton=document.getElementById('mode-cinema');
const modeStatus=document.getElementById('mode-status');
const cinemaPad=document.getElementById('cinema-pad');
const screenPointerLayer=document.getElementById('screen-pointer-layer');
const screenPointer=document.getElementById('screen-pointer');
let controlMode='mouse',manualMode=false,autoPlayingCount=0;
let pointerX=960,pointerY=540,displayWidth=1920,displayHeight=1080;
let touchStart=null,dragging=false,holdTimer=null;
let pendingClickTimer=null,pendingClickAt=0,pendingClickX=0,pendingClickY=0,doubleTapCandidate=false;
let lastTapAt=0,lastTapX=0,lastTapY=0; // cinema-mode double-tap gesture state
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
async function sendRemoteText(){
 const field=document.getElementById('remote-text');
 const value=field.value;
 if(!value.length)return;
 if(value.length>512){status.textContent='Максимум 512 символов';return;}
 const delivered=await send('TEXT:'+value);
 if(delivered){field.value='';status.textContent='Текст отправлен в активное поле телевизора';}
 else{status.textContent='Текст не принят. Проверь, что на телевизоре выделено поле ввода.';}
}
document.getElementById('remote-text-send').addEventListener('click',sendRemoteText);
document.getElementById('remote-text').addEventListener('keydown',event=>{if(event.key==='Enter'){event.preventDefault();sendRemoteText();}});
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
const tabNames=['remote','apps','files'];
function selectTab(name){
 if(name!=='remote'&&screenTimer!==null)stopScreen();
 tabNames.forEach(tab=>{
  document.getElementById(tab+'-panel').style.display=tab===name?'block':'none';
  document.getElementById('tab-'+tab).classList.toggle('active',tab===name);
 });
 if(name==='apps')loadApps();
 if(name==='files')loadFiles(currentFilesPath);
}
tabNames.forEach(name=>document.getElementById('tab-'+name).addEventListener('click',()=>selectTab(name)));

let remoteApps=[];
let currentAppsView='favorites';
async function loadApps(silent=false){
 try{
  const response=await fetch('/apps?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();if(!data.ok)throw new Error(data.message||'Ошибка списка');
  const previous=remoteApps;
  remoteApps=data.apps||[];
  if(!silent||previous.length!==remoteApps.length||previous.some((app,index)=>app.package!==remoteApps[index]?.package||app.favorite!==remoteApps[index]?.favorite||app.hidden!==remoteApps[index]?.hidden)){
   const list=document.getElementById('apps-list'),scrollTop=list.scrollTop;
   renderApps(remoteApps);list.scrollTop=scrollTop;
  }
 }catch(error){if(!silent)document.getElementById('apps-list').textContent='Не удалось получить список приложений.';}
}
function setAppsView(view){
 currentAppsView=view;
 document.getElementById('apps-view-favorites').classList.toggle('active',view==='favorites');
 document.getElementById('apps-view-all').classList.toggle('active',view==='all');
 renderApps(remoteApps);
}
function renderApps(apps){
 const list=document.getElementById('apps-list'),filter=document.getElementById('apps-search').value.trim().toLowerCase();
 list.replaceChildren();
 const visible=apps.filter(app=>!app.hidden&&app.launchable&&app.enabled);
 const favorites=visible.filter(app=>app.favorite);
 const source=currentAppsView==='favorites'?favorites:visible;
 const filtered=source.filter(app=>(app.label+' '+app.package).toLowerCase().includes(filter));
 document.getElementById('apps-count').textContent=currentAppsView==='favorites'
  ?'В избранном: '+favorites.length
  :'Доступно приложений: '+visible.length;
 if(!filtered.length){list.textContent=currentAppsView==='favorites'?'В избранном пока пусто. Добавь ★ во вкладке «Все приложения» или на телевизоре.':'Ничего не найдено.';return;}
 filtered.forEach(app=>{
  const row=document.createElement('div');row.className='app-entry';
  if(app.icon){const icon=document.createElement('img');icon.className='app-icon';icon.alt='';icon.src='data:image/png;base64,'+app.icon;row.append(icon);}
  const meta=document.createElement('div');meta.className='meta';
  const title=document.createElement('strong');title.textContent=app.label||app.package;
  const detail=document.createElement('small');detail.textContent=app.package;
  meta.append(title,detail);row.append(meta);
  const favorite=document.createElement('button');favorite.className='app-favorite'+(app.favorite?' is-favorite':'');favorite.textContent=app.favorite?'★':'☆';favorite.title=app.favorite?'Убрать из избранного':'Добавить в избранное';favorite.setAttribute('aria-label',favorite.title);
  favorite.addEventListener('click',()=>setAppFavorite(app.package,!app.favorite));row.append(favorite);
  const launch=document.createElement('button');launch.className='app-launch';launch.textContent='Открыть';launch.disabled=!app.launchable||!app.enabled;
  launch.addEventListener('click',()=>launchApp(app.package));row.append(launch);list.append(row);
 });
}
async function setAppFavorite(packageName,favorite){
 try{
  const response=await fetch('/apps/favorite?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:packageName,favorite})});
  const result=await response.json();if(!result.ok)throw new Error(result.message||'Не удалось обновить избранное');
  const app=remoteApps.find(item=>item.package===packageName);if(app)app.favorite=result.favorite;
  renderApps(remoteApps);status.textContent=result.message;
 }catch(error){status.textContent=error.message||'Не удалось изменить избранное';}
}
async function launchApp(packageName){
 try{
  const response=await fetch('/apps/launch?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({package:packageName,activity:remoteApps.find(app=>app.package===packageName)?.activity||'',category:remoteApps.find(app=>app.package===packageName)?.category||''})});
  const result=await response.json();status.textContent=result.message||'Запрос отправлен';
 }catch(error){status.textContent='Не удалось запустить приложение';}
}
document.getElementById('apps-refresh').addEventListener('click',()=>loadApps());
document.getElementById('apps-search').addEventListener('input',()=>renderApps(remoteApps));
document.getElementById('apps-view-favorites').addEventListener('click',()=>setAppsView('favorites'));
document.getElementById('apps-view-all').addEventListener('click',()=>setAppsView('all'));
document.addEventListener('visibilitychange',()=>{if(!document.hidden&&document.getElementById('apps-panel').style.display!=='none')loadApps();});
window.addEventListener('focus',()=>{if(document.getElementById('apps-panel').style.display!=='none')loadApps();});
async function syncFavoriteState(){
 try{
  const response=await fetch('/apps/state?k='+encodeURIComponent(token),{cache:'no-store'});
  const data=await response.json();if(!data.ok)return;
  const favorites=new Set(data.favorites||[]),hidden=new Set(data.hidden||[]);
  let changed=false;
  remoteApps.forEach(app=>{
   const favorite=favorites.has(app.package),isHidden=hidden.has(app.package);
   if(app.favorite!==favorite||app.hidden!==isHidden){app.favorite=favorite;app.hidden=isHidden;changed=true;}
  });
  if(changed){const list=document.getElementById('apps-list'),scrollTop=list.scrollTop;renderApps(remoteApps);list.scrollTop=scrollTop;}
 }catch(_){}
}
setInterval(()=>{if(!document.hidden&&document.getElementById('apps-panel').style.display!=='none')syncFavoriteState();},4000);
let currentFilesPath='/storage/emulated/0';
const selectedFilePaths=new Set();
let filesDialogConfirm=null;
const filesDialog=document.getElementById('files-dialog');
const filesDialogTitle=document.getElementById('files-dialog-title');
const filesDialogBody=document.getElementById('files-dialog-body');
const filesDialogConfirmButton=document.getElementById('files-dialog-confirm');
function showFilesDialog(title,build,confirmAction){
 filesDialogTitle.textContent=title;filesDialogBody.replaceChildren();filesDialogConfirm=confirmAction||null;
 build(filesDialogBody);filesDialogConfirmButton.hidden=!confirmAction;filesDialog.hidden=false;
}
function closeFilesDialog(){filesDialog.hidden=true;filesDialogBody.replaceChildren();filesDialogConfirm=null;}
document.getElementById('files-dialog-cancel').addEventListener('click',closeFilesDialog);
filesDialog.addEventListener('click',event=>{if(event.target===filesDialog)closeFilesDialog();});
filesDialogConfirmButton.addEventListener('click',async()=>{if(!filesDialogConfirm)return;const action=filesDialogConfirm;filesDialogConfirm=null;filesDialogConfirmButton.disabled=true;try{await action();}finally{filesDialogConfirmButton.disabled=false;closeFilesDialog();}});
function updateFileSelection(){
 const n=selectedFilePaths.size;document.getElementById('files-selection').classList.toggle('visible',n>0);
 document.getElementById('files-selected-count').textContent='Выбрано: '+n;
 document.getElementById('files-select-all').textContent=n?'Снять выбор':'Выбрать всё';
}
function selectedPaths(){return Array.from(selectedFilePaths);}
async function chooseDestination(){
 return await new Promise(resolve=>{
  let folder=currentFilesPath;
  const render=async()=>{
   filesDialogTitle.textContent='Выбрать папку назначения';filesDialogBody.replaceChildren();
   const where=document.createElement('div');where.className='files-pathbar';where.textContent=folder;filesDialogBody.append(where);
   const actions=document.createElement('div');actions.className='files-dialog-list';
   const choose=document.createElement('button');choose.textContent='✓ Выбрать эту папку';choose.addEventListener('click',()=>{resolve(folder);closeFilesDialog();});actions.append(choose);
   const up=document.createElement('button');up.textContent='↑ На уровень выше';up.addEventListener('click',()=>{folder=folder==='/'?'/':folder.substring(0,folder.lastIndexOf('/'))||'/';render();});actions.append(up);
   try{const response=await fetch('/files?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(folder),{cache:'no-store'});const data=await response.json();if(!data.ok)throw new Error();
    (data.entries||[]).filter(e=>e.directory).sort((a,b)=>a.name.localeCompare(b.name,'ru')).forEach(entry=>{const b=document.createElement('button');b.textContent='📁 '+entry.name+'  ›';b.addEventListener('click',()=>{folder=(folder==='/'?'':folder)+'/'+entry.name;render();});actions.append(b);});
   }catch(_){const err=document.createElement('small');err.textContent='Не удалось прочитать папки';actions.append(err);}
   filesDialogBody.append(actions);filesDialogConfirmButton.hidden=true;
  };
  filesDialog.hidden=false;render();
  document.getElementById('files-dialog-cancel').onclick=()=>{closeFilesDialog();resolve(null);};
 });
}
async function runBulk(action){
 const paths=selectedPaths();if(!paths.length)return;
 if(action==='delete'&&!confirm('Удалить выбранные '+paths.length+' объектов? Это действие нельзя отменить.'))return;
 let destination='';if(action==='move'||action==='copy'){destination=await chooseDestination();if(!destination)return;}
 await operateOnFile({op:'batch',action,paths,destination},currentFilesPath);
 selectedFilePaths.clear();updateFileSelection();
}
function textEntryDialog(title,placeholder,initial,onDone){
 showFilesDialog(title,el=>{const input=document.createElement('input');input.type='text';input.value=initial||'';input.placeholder=placeholder;input.autocapitalize='off';input.spellcheck=false;input.maxLength=120;input.id='files-dialog-input';el.append(input);setTimeout(()=>input.focus(),30);},
 async()=>{const value=document.getElementById('files-dialog-input')?.value.trim()||'';if(value)await onDone(value);});
}
function showFileProperties(entry,fullPath){
 showFilesDialog('Свойства',el=>{[
  entry.directory?'Тип: папка':'Тип: файл','Имя: '+entry.name,
  'Размер: '+(entry.directory?'—':Number(entry.size||0).toLocaleString('ru-RU')+' байт'),'Путь: '+fullPath
 ].forEach(value=>{const p=document.createElement('div');p.textContent=value;el.append(p);});},null);
}
async function showSingleFileMenu(entry,fullPath){
 showFilesDialog(entry.directory?'Действия с папкой':'Действия с файлом',el=>{
  const actions=[];
  if(!entry.directory)actions.push(['Скачать файл',()=>{location.href='/file?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(fullPath);}]);
  actions.push(['Переименовать',()=>textEntryDialog('Переименовать','Новое имя',entry.name,async name=>operateOnFile({op:'rename',path:fullPath,name},currentFilesPath))]);
  actions.push(['Переместить',async()=>{const d=await chooseDestination();if(d)await operateOnFile({op:'move',path:fullPath,destination:d},currentFilesPath);}]);
  actions.push(['Копировать',async()=>{const d=await chooseDestination();if(d)await operateOnFile({op:'copy',path:fullPath,destination:d},currentFilesPath);}]);
  actions.push(['Удалить',async()=>{if(confirm('Удалить этот объект?'))await operateOnFile({op:'delete',path:fullPath},currentFilesPath);}]);
  actions.push(['Свойства',()=>showFileProperties(entry,fullPath)]);
  actions.forEach(([label,run])=>{const b=document.createElement('button');b.textContent=label;b.addEventListener('click',()=>{closeFilesDialog();run();});el.append(b);});
 },null);
}
async function loadFiles(path){
 const list=document.getElementById('files-list'),label=document.getElementById('files-path-label');list.textContent='Читаю каталог…';
 try{
  const response=await fetch('/files?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(path),{cache:'no-store'});
  const data=await response.json();if(!data.ok)throw new Error(data.message||'Каталог недоступен');
  currentFilesPath=data.path;label.textContent=data.path==='/storage/emulated/0'?'Внутренняя память':data.path;
  selectedFilePaths.clear();updateFileSelection();list.replaceChildren();
  const entries=data.entries||[];entries.sort((a,b)=>(a.directory===b.directory?0:a.directory?-1:1)||a.name.localeCompare(b.name,'ru'));
  if(data.path!=='/'){const parent=document.createElement('button');parent.textContent='↑ ..';parent.addEventListener('click',()=>loadFiles(data.parent));list.append(parent);}
  if(!entries.length){list.textContent='Папка пуста.';return;}
  entries.forEach(entry=>{
   const fullPath=(data.path==='/'?'':data.path)+'/'+entry.name;
   const row=document.createElement('div');row.className='file-row';
   const check=document.createElement('input');check.type='checkbox';check.className='file-check';check.setAttribute('aria-label','Выбрать '+entry.name);
   check.addEventListener('change',()=>{if(check.checked){selectedFilePaths.add(fullPath);row.classList.add('selected');}else{selectedFilePaths.delete(fullPath);row.classList.remove('selected');}updateFileSelection();});
   const main=document.createElement('button');main.type='button';main.className='file-main';
   const title=document.createElement('strong');title.textContent=(entry.directory?'📁 ':'📄 ')+entry.name;
   const detail=document.createElement('small');detail.textContent=entry.directory?'Папка':Number(entry.size||0).toLocaleString('ru-RU')+' байт';
   main.append(title,detail);main.addEventListener('click',()=>entry.directory?loadFiles(fullPath):location.href='/file?k='+encodeURIComponent(token)+'&path='+encodeURIComponent(fullPath));
   const more=document.createElement('button');more.type='button';more.className='file-more';more.textContent='⋯';more.setAttribute('aria-label','Действия');more.addEventListener('click',()=>showSingleFileMenu(entry,fullPath));
   row.append(check,main,more);list.append(row);
  });
 }catch(error){list.textContent='Каталог недоступен. Проверь root и путь.';}
}
async function operateOnFile(payload,refreshPath){
 try{
  const response=await fetch('/files/op?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});
  const result=await response.json();status.textContent=result.message||'Готово';
  if(!result.ok)alert(result.message||'Операция выполнена не полностью');
  await loadFiles(refreshPath);
 }catch(error){alert('Не удалось выполнить операцию.');}
}
document.getElementById('files-mkdir').addEventListener('click',()=>textEntryDialog('Новая папка','Название папки','',async name=>operateOnFile({op:'mkdir',path:currentFilesPath,name},currentFilesPath)));
const filesUploadInput=document.getElementById('files-upload-input');
const filesAddButton=document.getElementById('files-add');
const filesUploadStatus=document.getElementById('files-upload-status');
filesAddButton.addEventListener('click',()=>filesUploadInput.click());
filesUploadInput.addEventListener('change',async()=>{
 const files=Array.from(filesUploadInput.files||[]);
 if(!files.length)return;
 filesAddButton.disabled=true;
 try{
  for(const file of files){
   if(file.size===0)throw new Error(file.name+': пустой файл');
   if(file.size>100*1024*1024)throw new Error(file.name+': размер больше 100 МБ');
   const bytesPerChunk=32*1024;
   const random=new Uint8Array(16);crypto.getRandomValues(random);
   const uploadId=Array.from(random,b=>b.toString(16).padStart(2,'0')).join('');
   let offset=0;
   while(offset<file.size){
    const part=new Uint8Array(await file.slice(offset,Math.min(offset+bytesPerChunk,file.size)).arrayBuffer());
    let binary='';for(let i=0;i<part.length;i++)binary+=String.fromCharCode(part[i]);
    const data=btoa(binary),nextOffset=offset+part.length;
    filesUploadStatus.textContent='Отправляю '+file.name+' · '+Math.round(nextOffset/file.size*100)+'%';
    const response=await fetch('/files/upload?k='+encodeURIComponent(token),{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({path:currentFilesPath,name:file.name,uploadId,offset,totalBytes:file.size,data,final:nextOffset===file.size})});
    const result=await response.json();if(!response.ok||!result.ok)throw new Error(result.message||'Ошибка загрузки '+file.name);
    offset=nextOffset;
   }
   filesUploadStatus.textContent='Добавлен файл: '+file.name;
  }
  await loadFiles(currentFilesPath);
 }catch(error){filesUploadStatus.textContent=error.message||'Не удалось загрузить файл';}
 finally{filesAddButton.disabled=false;filesUploadInput.value='';}
});

document.getElementById('files-up').addEventListener('click',()=>{const path=currentFilesPath;loadFiles(path==='/'?'/':path.substring(0,path.lastIndexOf('/'))||'/');});
document.getElementById('files-select-all').addEventListener('click',()=>{
 const checks=Array.from(document.querySelectorAll('#files-list .file-check'));
 const select=checks.some(check=>!check.checked);
 checks.forEach(check=>{check.checked=select;check.dispatchEvent(new Event('change'));});
});
document.getElementById('files-clear-selection').addEventListener('click',()=>{
 selectedFilePaths.clear();document.querySelectorAll('#files-list .file-check').forEach(check=>{check.checked=false;check.closest('.file-row')?.classList.remove('selected');});updateFileSelection();
});
document.getElementById('files-bulk-delete').addEventListener('click',()=>runBulk('delete'));
document.getElementById('files-bulk-copy').addEventListener('click',()=>runBulk('copy'));
document.getElementById('files-bulk-move').addEventListener('click',()=>runBulk('move'));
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
  el.textContent='myRemote / Android TV Remote: '+data.message;
  el.style.color=data.sessionPort?'#55d8c8':'#9fb4c4';
 }catch(error){el.textContent='myRemote / Android TV Remote: проверка недоступна';}
}
checkProtocol();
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
        if (displayPowerReceiverRegistered) {
            try { unregisterReceiver(displayPowerReceiver) } catch (_: Exception) { }
            displayPowerReceiverRegistered = false
        }
        releaseRemoteWakeLocks()
        try {
            val audioManager = getSystemService(AudioManager::class.java)
            if (audioPlaybackMonitorRegistered) {
                audioManager?.unregisterAudioPlaybackCallback(assistantAudioPlaybackCallback)
            }
        } catch (_: Exception) { }
        audioPlaybackMonitorRegistered = false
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
