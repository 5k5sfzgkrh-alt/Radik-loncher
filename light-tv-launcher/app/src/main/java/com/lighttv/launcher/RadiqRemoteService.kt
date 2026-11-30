package com.lighttv.launcher

import android.app.Notification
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
import android.net.wifi.WifiManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Foreground, local-network-only remote server. It deliberately outlives the QR Activity,
 * so returning to the launcher home screen does not disconnect the paired iPhone.
 */
class RadiqRemoteService : Service() {
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var token: String = ""
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiWakeLock: WifiManager.WifiLock? = null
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
        lastCommandSequence = getSharedPreferences("radiq_remote_pairing", MODE_PRIVATE)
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
                NotificationChannel(CHANNEL_ID, "Radiq Remote", NotificationManager.IMPORTANCE_LOW).apply {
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
            .setContentTitle("Radiq: пульт активен")
            .setContentText("iPhone может управлять телевизором в локальной сети")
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
                    Thread({ handleClient(client) }, "radiq-remote-client").apply { isDaemon = true; start() }
                }
            } catch (_: Exception) {
                serverReady = false
                serverUrl = ""
            }
        }, "radiq-remote-server").apply { isDaemon = true; start() }
    }

    /**
     * Keep the pairing URL stable across service restarts so the iPhone Home Screen
     * shortcut remains usable. The random token is private to this TV installation.
     */
    private fun getOrCreateStableToken(): String {
        val prefs = getSharedPreferences("radiq_remote_pairing", MODE_PRIVATE)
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
            if (method == "GET" && path == "/state") {
                respond(client, 200, "application/json; charset=utf-8", readRemoteState().toString())
                return
            }
            if (method == "GET" && path == "/manifest.webmanifest") {
                val manifest = """{"id":"/?k=$token","name":"Radiq Remote","short_name":"Radiq","start_url":"/?k=$token","scope":"/","display":"standalone","background_color":"#101820","theme_color":"#101820"}"""
                respond(client, 200, "application/manifest+json; charset=utf-8", manifest)
                return
            }
            if (method == "GET" && path == "/") {
                respond(client, 200, "text/html; charset=utf-8", remoteHtml())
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
                val body = CharArray(length)
                var offset = 0
                while (offset < length) {
                    val count = reader.read(body, offset, length - offset)
                    if (count <= 0) break
                    offset += count
                }
                val payload = try { JSONObject(String(body, 0, offset)) } catch (_: Exception) { JSONObject() }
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
                val body = CharArray(length)
                var offset = 0
                while (offset < length) {
                    val count = reader.read(body, offset, length - offset)
                    if (count <= 0) break
                    offset += count
                }
                val payload = try { JSONObject(String(body, 0, offset)) } catch (_: Exception) { JSONObject() }
                val action = payload.optString("action")
                val x = payload.optInt("x", -1)
                val y = payload.optInt("y", -1)
                val ok = executeMouseEvent(action, x, y)
                respond(client, if (ok) 200 else 400, "application/json; charset=utf-8", """{"ok":$ok}""")
                return
            }
            if (method == "POST" && path == "/apk/download") {
                val contentType = headers["content-type"] ?: ""
                val length = (headers["content-length"] ?: "-1").toIntOrNull() ?: -1
                if (!contentType.startsWith("application/json", true) || length !in 2..8192) {
                    respond(client, 400, "application/json; charset=utf-8", """{"ok":false,"message":"Некорректный запрос"}""")
                    return
                }
                val body = CharArray(length)
                var offset = 0
                while (offset < length) {
                    val count = reader.read(body, offset, length - offset)
                    if (count <= 0) break
                    offset += count
                }
                val payload = try { JSONObject(String(body, 0, offset)) } catch (_: Exception) { JSONObject() }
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
                val length = (headers["content-length"] ?: "0").toIntOrNull()?.coerceIn(0, 2048) ?: 0
                val body = CharArray(length)
                var offset = 0
                while (offset < length) {
                    val count = reader.read(body, offset, length - offset)
                    if (count <= 0) break
                    offset += count
                }
                val payload = try { JSONObject(String(body, 0, offset)) } catch (_: Exception) { JSONObject() }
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
        getSharedPreferences("radiq_remote_pairing", MODE_PRIVATE)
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

    /** Inject Android SOURCE_MOUSE events so the TV receives a real pointer, not a touch tap. */
    @Synchronized
    private fun executeMouseEvent(action: String, x: Int, y: Int): Boolean {
        if (x !in 0..16384 || y !in 0..16384 || !refreshRemotePowerState()) return false
        val event = when (action) {
            "move" -> listOf("mouse", "motionevent", "MOVE", x.toString(), y.toString())
            "down" -> listOf("mouse", "motionevent", "DOWN", x.toString(), y.toString())
            "up" -> listOf("mouse", "motionevent", "UP", x.toString(), y.toString())
            "click" -> listOf("mouse", "tap", x.toString(), y.toString())
            // SOURCE_MOUSE scroll events are required for browser/list scrolling;
            // DPAD key events only move focus and do not behave like a mouse wheel.
            "scrollUp" -> listOf("mouse", "scroll", x.toString(), y.toString(), "--axis", "VSCROLL,1")
            "scrollDown" -> listOf("mouse", "scroll", x.toString(), y.toString(), "--axis", "VSCROLL,-1")
            "scrollLeft" -> listOf("mouse", "scroll", x.toString(), y.toString(), "--axis", "HSCROLL,-1")
            "scrollRight" -> listOf("mouse", "scroll", x.toString(), y.toString(), "--axis", "HSCROLL,1")
            else -> return false
        }
        return runInputCommand(event)
    }

    /** Inject a real touch at the source screenshot coordinates, using the TV's root shell. */
    @Synchronized
    private fun executeScreenTap(x: Int, y: Int): Boolean {
        if (x !in 0..16384 || y !in 0..16384 || !refreshRemotePowerState()) return false
        return runInputCommand(listOf("tap", x.toString(), y.toString()))
    }

    private fun executeKey(key: String): Boolean {
        if (key == "POWER") return executePowerToggle()
        return runInputCommand(listOf("keyevent", key))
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
                    "RadiqRemote:Cpu"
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
                    "RadiqRemote:Wifi"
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

    private fun executeText(value: String): Boolean {
        if (value.length !in 1..80 || !value.matches(Regex("[\\p{L}\\p{N} _.,!?@:+-]+"))) return false
        return RadiqKeyboardService.submitRemoteText(value)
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
<meta name="apple-mobile-web-app-title" content="Radiq">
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
.tabs{display:grid;grid-template-columns:1fr 1fr;gap:8px;margin:8px 0 14px}
.tabs .tab{background:#263b4b;min-height:44px;font-weight:600}
.tabs .tab.active{background:#087f70}
#apk-panel{display:none}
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
.touchpad,.cinema-pad{height:190px;border:2px solid #1689c7;border-radius:10px;background:linear-gradient(145deg,#172d3e,#0c1721);touch-action:none;user-select:none;-webkit-user-select:none;position:relative;display:flex;align-items:center;justify-content:center;text-align:center;color:#b7c7d2;margin:8px 0 14px}
.touchpad:after{content:"";position:absolute;inset:10px;border:1px dashed #41647a;border-radius:7px;pointer-events:none}
.touchpad small,.cinema-pad small{display:block;font-size:12px}
.pointer-dot{position:absolute;width:14px;height:14px;border:2px solid #fff;background:#1689c7;border-radius:50%;box-shadow:0 0 0 5px #1689c744;left:50%;top:50%;transform:translate(-50%,-50%);pointer-events:none;display:none}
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
<div class="status" id="s">●</div>
<input class="haptic-switch" id="haptic-switch" type="checkbox" switch aria-hidden="true" tabindex="-1">
<label class="haptic-label" id="haptic-label" for="haptic-switch" aria-hidden="true"></label>
<div class="tabs"><button type="button" class="tab active" id="tab-remote">Пульт</button><button type="button" class="tab" id="tab-apk">Передача APK</button></div>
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
<img id="screen" alt="Экран телевизора">
</div>

</section>

<div class="modebar" aria-label="Режим управления">
<button type="button" id="mode-mouse" class="active">МЫШЬ</button>
<button type="button" id="mode-cinema">КИНО · ЖЕСТЫ</button>
</div>
<div class="mode-status" id="mode-status">● Мышь активна · управление курсором ТВ</div>
<div class="touchpad" id="touchpad" role="application" aria-label="Сенсорная панель мыши">
<div><strong>СЕНСОРНАЯ ПАНЕЛЬ</strong><small>Проводи пальцем — курсор на телевизоре</small><small>Касание — клик · удержание и движение — перетаскивание</small></div>
<div class="pointer-dot" id="pointer-dot"></div>
</div>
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
<input id="remote-text" type="text" maxlength="80" autocomplete="off" autocapitalize="sentences" enterkeyhint="send" placeholder="Текст на телевизор">
<button id="remote-text-send" type="button">Отправить</button>
</section>
</section>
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
const activePointers=new Map();
let gesture=null;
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
const touchpad=document.getElementById('touchpad');
const cinemaPad=document.getElementById('cinema-pad');
const pointerDot=document.getElementById('pointer-dot');
let controlMode='mouse',manualMode=false,autoPlayingCount=0;
let pointerX=960,pointerY=540,displayWidth=1920,displayHeight=1080;
let touchStart=null,lastTapAt=0,lastTapX=0,lastTapY=0,pendingClickTimer=null;
let touchpadPointers=new Map(),scrolling=false,scrollAxis=null,lastScrollX=0,lastScrollY=0,lastScrollAt=0;
let stateTimer=null,stateBusy=false;
function setControlMode(mode,manual){
 controlMode=mode;
 if(manual)manualMode=true;
 mouseModeButton.classList.toggle('active',mode==='mouse');
 cinemaModeButton.classList.toggle('active',mode==='cinema');
 touchpad.style.display=mode==='mouse'?'flex':'none';
 cinemaPad.style.display=mode==='cinema'?'flex':'none';
 modeStatus.textContent=mode==='mouse'?'● Мышь активна · управление курсором ТВ':'● Киноактивен · мышь отключена, жесты включены';
 modeStatus.style.color=mode==='mouse'?'#65b9ff':'#55d8c8';
}
mouseModeButton.addEventListener('click',()=>{
 if(controlMode==='mouse'&&manualMode){manualMode=false;modeStatus.textContent='● Автоматическое переключение включено';pollRemoteState();}
 else setControlMode('mouse',true);
});
cinemaModeButton.addEventListener('click',()=>{
 if(controlMode==='cinema'&&manualMode){manualMode=false;modeStatus.textContent='● Автоматическое переключение включено';pollRemoteState();}
 else setControlMode('cinema',true);
});
async function sendPointer(action,x,y){
 try{
  const response=await fetch('/pointer?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},
   body:JSON.stringify({action,x:Math.round(x),y:Math.round(y)})
  });
  const result=await response.json();
  if(!result.ok)status.textContent='Указатель ТВ не принял событие';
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
 },32);
}
function updatePointerDot(){
 const rect=touchpad.getBoundingClientRect();
 pointerDot.style.left=(Math.max(0,Math.min(1,pointerX/displayWidth))*rect.width)+'px';
 pointerDot.style.top=(Math.max(0,Math.min(1,pointerY/displayHeight))*rect.height)+'px';
 pointerDot.style.display='block';
}
function averageTouchPosition(){
 const points=Array.from(touchpadPointers.values());
 return {
  x:points.reduce((sum,p)=>sum+p.x,0)/points.length,
  y:points.reduce((sum,p)=>sum+p.y,0)/points.length
 };
}
function registerTouchpadTap(x,y){
 const now=Date.now();
 if(pendingClickTimer!==null&&now-lastTapAt<=280&&Math.hypot(x-lastTapX,y-lastTapY)<36){
  clearTimeout(pendingClickTimer);pendingClickTimer=null;
  lastTapAt=0;
  // Two distinct mouse taps are required for a native double-click.
  sendPointer('click',pointerX,pointerY).then(()=>setTimeout(()=>sendPointer('click',pointerX,pointerY),70));
  return;
 }
 if(pendingClickTimer!==null){clearTimeout(pendingClickTimer);pendingClickTimer=null;sendPointer('click',pointerX,pointerY);}
 lastTapAt=now;lastTapX=x;lastTapY=y;
 pendingClickTimer=setTimeout(()=>{
  pendingClickTimer=null;
  sendPointer('click',pointerX,pointerY);
 },280);
}
touchpad.addEventListener('pointerdown',event=>{
 if(controlMode!=='mouse')return;
 event.preventDefault();
 touchpad.setPointerCapture(event.pointerId);
 touchpadPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(touchpadPointers.size>=2){
  touchStart=null;scrolling=true;scrollAxis=null;
  const average=averageTouchPosition();
  lastScrollX=average.x;lastScrollY=average.y;lastScrollAt=0;
  return;
 }
 touchStart={x:event.clientX,y:event.clientY,lastX:event.clientX,lastY:event.clientY,moved:false};
});
touchpad.addEventListener('pointermove',event=>{
 if(controlMode!=='mouse')return;
 if(touchpadPointers.has(event.pointerId))touchpadPointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(scrolling&&touchpadPointers.size>=2){
  const average=averageTouchPosition();
  const dx=average.x-lastScrollX,dy=average.y-lastScrollY;
  if(!scrollAxis&&Math.max(Math.abs(dx),Math.abs(dy))>=12){
   scrollAxis=Math.abs(dy)>=Math.abs(dx)?'vertical':'horizontal';
  }
  const delta=scrollAxis==='vertical'?dy:dx;
  if(scrollAxis&&Math.abs(delta)>=16&&Date.now()-lastScrollAt>=75){
   const action=scrollAxis==='vertical'?(delta<0?'scrollUp':'scrollDown'):(delta<0?'scrollLeft':'scrollRight');
   sendPointer(action,pointerX,pointerY);
   lastScrollX=average.x;lastScrollY=average.y;lastScrollAt=Date.now();
  }
  return;
 }
 if(!touchStart||!touchpadPointers.has(event.pointerId))return;
 const dx=event.clientX-touchStart.lastX,dy=event.clientY-touchStart.lastY;
 if(Math.abs(event.clientX-touchStart.x)+Math.abs(event.clientY-touchStart.y)>5)touchStart.moved=true;
 if(touchStart.moved){
  // Relative trackpad motion: a short finger movement moves the pointer smoothly,
  // without stretching every swipe across the full TV display.
  const sensitivity=1.7;
  pointerX=Math.max(0,Math.min(displayWidth-1,pointerX+dx*sensitivity));
  pointerY=Math.max(0,Math.min(displayHeight-1,pointerY+dy*sensitivity));
  updatePointerDot();queuePointerMove();
 }
 touchStart.lastX=event.clientX;touchStart.lastY=event.clientY;
});
function finishTouchpad(event){
 const wasTwoFinger=scrolling;
 touchpadPointers.delete(event.pointerId);
 if(wasTwoFinger){
  if(touchpadPointers.size<2){scrolling=false;scrollAxis=null;touchpadPointers.clear();}
  touchStart=null;return;
 }
 if(!touchStart)return;
 if(!touchStart.moved)registerTouchpadTap(event.clientX,event.clientY);
 touchStart=null;
}
touchpad.addEventListener('pointerup',finishTouchpad);
touchpad.addEventListener('pointercancel',event=>{
 touchpadPointers.delete(event.pointerId);
 touchStart=null;scrolling=false;scrollAxis=null;touchpadPointers.clear();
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
async function pollRemoteState(){
 if(stateBusy||document.visibilityState==='hidden')return;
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
pollRemoteState();stateTimer=setInterval(pollRemoteState,2500);
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')pollRemoteState();});
function applyZoom(){
 zoom=Math.max(1,Math.min(4,zoom));
 if(zoom===1){panX=0;panY=0;}
 const maxX=screenFrame.clientWidth*(zoom-1)/2;
 const maxY=screenFrame.clientHeight*(zoom-1)/2;
 panX=Math.max(-maxX,Math.min(maxX,panX));
 panY=Math.max(-maxY,Math.min(maxY,panY));
 screen.style.transform='translate3d('+panX+'px,'+panY+'px,0) scale('+zoom+')';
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
 screen.onload=()=>{screenBusy=false;status.textContent='Снимок экрана ТВ получен';};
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
 const value=field.value.trim();
 if(!value)return;
 const delivered=await send('TEXT:'+value);
 if(delivered){field.value='';status.textContent='Текст передан в активное поле ТВ';}
 else{status.textContent='Не удалось передать текст. Выбери «Клавиатура Radiq» в настройках ввода ТВ.';}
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
 screenBusy=false;screen.onload=null;screen.onerror=null;screen.removeAttribute('src');screenFrame.style.display='none';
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
function distance(a,b){return Math.hypot(a.x-b.x,a.y-b.y);}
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
async function sendScreenTap(clientX,clientY){
 const point=sourcePoint(clientX,clientY);
 if(!point)return;
 try{
  const response=await fetch('/tap?k='+encodeURIComponent(token),{
   method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(point)
  });
  const result=await response.json();
  status.textContent=result.ok?'Нажатие на ТВ отправлено':'Не удалось нажать на экран ТВ';
 }catch(e){status.textContent='Нет связи с телевизором';}
}
screenFrame.addEventListener('pointerdown',event=>{
 event.preventDefault();
 screenFrame.setPointerCapture(event.pointerId);
 activePointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(activePointers.size===2){
  const pair=Array.from(activePointers.values());
  gesture={type:'pinch',distance:distance(pair[0],pair[1]),zoom};
 }else if(activePointers.size===1){
  gesture={type:'single',startX:event.clientX,startY:event.clientY,lastX:event.clientX,lastY:event.clientY,startPanX:panX,startPanY:panY,moved:false};
 }
});
screenFrame.addEventListener('pointermove',event=>{
 if(!activePointers.has(event.pointerId))return;
 activePointers.set(event.pointerId,{x:event.clientX,y:event.clientY});
 if(activePointers.size===2){
  const pair=Array.from(activePointers.values());
  if(gesture&&gesture.type==='pinch'){
   const next=gesture.zoom*distance(pair[0],pair[1])/Math.max(1,gesture.distance);
   setZoom(next);
  }
 }else if(activePointers.size===1&&gesture&&gesture.type==='single'){
  const dx=event.clientX-gesture.startX,dy=event.clientY-gesture.startY;
  if(Math.abs(dx)+Math.abs(dy)>7)gesture.moved=true;
  if(zoom>1){panX=gesture.startPanX+dx;panY=gesture.startPanY+dy;applyZoom();}
  gesture.lastX=event.clientX;gesture.lastY=event.clientY;
 }
});
function finishPointer(event){
 const wasSingle=activePointers.size===1&&gesture&&gesture.type==='single';
 const shouldTap=wasSingle&&!gesture.moved&&zoom>=1;
 activePointers.delete(event.pointerId);
 if(shouldTap)sendScreenTap(event.clientX,event.clientY);
 if(activePointers.size===1){
  const remaining=Array.from(activePointers.entries())[0];
  gesture={type:'single',startX:remaining[1].x,startY:remaining[1].y,lastX:remaining[1].x,lastY:remaining[1].y,startPanX:panX,startPanY:panY,moved:true};
 }else if(activePointers.size===0){gesture=null;}
}
screenFrame.addEventListener('pointerup',finishPointer);
screenFrame.addEventListener('pointercancel',event=>{activePointers.delete(event.pointerId);gesture=null;});
document.getElementById('tab-remote').addEventListener('click',()=>{
 document.getElementById('remote-panel').style.display='block';
 document.getElementById('apk-panel').style.display='none';
 document.getElementById('tab-remote').classList.add('active');
 document.getElementById('tab-apk').classList.remove('active');
});
document.getElementById('tab-apk').addEventListener('click',()=>{
 if(screenTimer!==null)stopScreen();
 document.getElementById('remote-panel').style.display='none';
 document.getElementById('apk-panel').style.display='block';
 document.getElementById('tab-apk').classList.add('active');
 document.getElementById('tab-remote').classList.remove('active');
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
healthTimer=setInterval(checkConnection,15000);
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')checkConnection();});
window.addEventListener('pageshow',checkConnection);
window.addEventListener('pagehide',()=>{
 screenActive=false;
 if(screenTimer!==null)clearTimeout(screenTimer);
 screenTimer=null;
 if(healthTimer!==null)clearInterval(healthTimer);
 healthTimer=null;
 if(stateTimer!==null)clearInterval(stateTimer);
 stateTimer=null;
});
</script></body></html>
""".trimIndent()

    override fun onDestroy() {
        serverReady = false
        serverUrl = ""
        try { serverSocket?.close() } catch (_: Exception) { }
        worker?.interrupt()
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
        private const val CHANNEL_ID = "radiq_remote_service"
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
