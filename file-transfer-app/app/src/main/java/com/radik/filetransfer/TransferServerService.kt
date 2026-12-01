package com.radik.filetransfer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class TransferServerService : Service() {
    companion object {
        @Volatile var statusText: String = "Ожидание запуска…"
        private const val PORT = 8765
        private const val CHANNEL = "transfer_files"
    }

    private val running = AtomicBoolean(false)
    private val clients = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(1, notification("Приёмник готов"))
        startServer()
    }

    private fun startServer() {
        if (!running.compareAndSet(false, true)) return
        acceptThread = Thread {
            try {
                server = ServerSocket(PORT, 20)
                statusText = "Готово. Порт $PORT открыт."
                while (running.get()) {
                    val socket = server!!.accept()
                    clients.execute { handle(socket) }
                }
            } catch (e: Exception) {
                if (running.get()) statusText = "Ошибка приёмника: ${e.message ?: "неизвестно"}"
            }
        }.apply { name = "TransferFiles-HTTP"; start() }
    }

    private fun handle(socket: Socket) {
        socket.use { client ->
            client.soTimeout = 120_000
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream())
            try {
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) { respond(output, 400, "Bad request"); return }
                val method = parts[0]
                val target = parts[1]
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val p = line.indexOf(':')
                    if (p > 0) headers[line.substring(0, p).trim().lowercase()] = line.substring(p + 1).trim()
                }
                if (method == "GET" && (target == "/" || target.startsWith("/?"))) {
                    respond(output, 200, html(), "text/html; charset=utf-8")
                    return
                }
                if (method == "GET" && target == "/health") {
                    respond(output, 200, "{\"ok\":true}", "application/json")
                    return
                }
                if (method == "POST" && target.startsWith("/upload?name=")) {
                    val name = URLDecoder.decode(target.substringAfter("name="), "UTF-8")
                    val safeName = name.substringAfterLast('/').substringAfterLast('\\')
                        .filter { it.isLetterOrDigit() || it in " ._()-[]" }.take(120)
                    if (!safeName.lowercase().endsWith(".apk")) { respond(output, 415, "Разрешены только APK"); return }
                    val length = headers["content-length"]?.toLongOrNull()
                    if (length == null || length <= 0 || length > 700L * 1024 * 1024) {
                        respond(output, 413, "Недопустимый размер файла"); return
                    }
                    val uri = saveApk(input, length, safeName)
                    statusText = "Сохранён: $safeName"
                    respond(output, 200, "{\"ok\":true,\"name\":\"${jsonEscape(safeName)}\",\"path\":\"Download/Трансфер файлов\"}", "application/json")
                    return
                }
                respond(output, 404, "Not found")
            } catch (e: Exception) {
                statusText = "Ошибка передачи: ${e.message ?: "ошибка"}"
                try { respond(output, 500, "Ошибка сохранения файла") } catch (_: Exception) { }
            }
        }
    }

    private fun saveApk(input: InputStream, length: Long, name: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Трансфер файлов")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Не удалось создать файл в Download")
        try {
            contentResolver.openOutputStream(uri, "w")!!.use { out ->
                val buffer = ByteArray(64 * 1024)
                var remaining = length
                while (remaining > 0) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                    if (count < 0) throw IllegalStateException("Соединение прервано")
                    out.write(buffer, 0, count)
                    remaining -= count
                }
                out.flush()
            }
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            contentResolver.update(uri, done, null, null)
            return uri
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun readLine(input: InputStream): String? {
        val bytes = ArrayList<Byte>()
        while (bytes.size < 8192) {
            val b = input.read()
            if (b < 0) return if (bytes.isEmpty()) null else bytes.toByteArray().toString(Charsets.UTF_8)
            if (b == 10) break
            if (b != 13) bytes.add(b.toByte())
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }

    private fun respond(out: BufferedOutputStream, code: Int, body: String, type: String = "text/plain; charset=utf-8") {
        val data = body.toByteArray(Charsets.UTF_8)
        val reason = if (code == 200) "OK" else if (code == 404) "Not Found" else "Error"
        out.write("HTTP/1.1 $code $reason\r\nContent-Type: $type\r\nContent-Length: ${data.size}\r\nConnection: close\r\nCache-Control: no-store\r\n\r\n".toByteArray())
        out.write(data)
        out.flush()
    }

    private fun html() = """<!doctype html><html lang="ru"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Трансфер файлов</title>
<style>body{font:17px -apple-system,Arial;background:#101820;color:#fff;margin:0;padding:24px}main{max-width:560px;margin:8vh auto;background:#1c2a36;border-radius:20px;padding:24px}h1{font-size:27px}p{color:#cbd5df;line-height:1.5}input,button{width:100%;box-sizing:border-box;margin-top:18px;padding:16px;border:0;border-radius:12px;font-size:17px}button{background:#42a5f5;color:#06121b;font-weight:700}#status{margin-top:20px;white-space:pre-wrap}</style>
<main><h1>Трансфер файлов</h1><p>Выбери APK на iPhone. Телефон и телевизор должны быть подключены к одной сети Wi-Fi.</p><input id="file" type="file" accept=".apk,application/vnd.android.package-archive"><button id="send">Отправить на телевизор</button><div id="status">Ожидаю файл…</div></main>
<script>const f=document.querySelector('#file'),s=document.querySelector('#status'),b=document.querySelector('#send');b.onclick=()=>{const file=f.files[0];if(!file){s.textContent='Сначала выбери APK.';return}if(!file.name.toLowerCase().endsWith('.apk')){s.textContent='Можно отправлять только APK.';return}b.disabled=true;s.textContent='Передача: 0%';const x=new XMLHttpRequest();x.open('POST','/upload?name='+encodeURIComponent(file.name));x.upload.onprogress=e=>{if(e.lengthComputable)s.textContent='Передача: '+Math.round(e.loaded/e.total*100)+'%'};x.onload=()=>{b.disabled=false;try{const r=JSON.parse(x.responseText);s.textContent=x.status===200?'Готово! '+r.name+' сохранён в Download/Трансфер файлов':'Ошибка: '+x.responseText}catch(e){s.textContent='Ошибка передачи: '+x.status}};x.onerror=()=>{b.disabled=false;s.textContent='Соединение прервано. Проверь Wi-Fi.'};x.send(file)};</script></html>"""

    private fun jsonEscape(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Трансфер файлов", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
        return builder.setContentTitle("Трансфер файлов").setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done).setOngoing(true).build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        running.set(false)
        try { server?.close() } catch (_: Exception) { }
        clients.shutdownNow()
        super.onDestroy()
    }
}
