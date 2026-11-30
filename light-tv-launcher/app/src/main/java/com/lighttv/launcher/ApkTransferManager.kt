package com.lighttv.launcher

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Explicit APK transfer helper used only by the authenticated /apk endpoints.
 * Downloads are restricted to HTTPS and stored in app-private cache. Installation
 * happens only after a separate /apk/install request.
 */
object ApkTransferManager {
    private const val MAX_APK_BYTES = 128L * 1024L * 1024L
    private const val CONNECT_TIMEOUT_MS = 15000
    private const val READ_TIMEOUT_MS = 30000

    @JvmStatic
    fun download(context: Context, urlText: String, expectedSha256: String): JSONObject {
        var connection: HttpURLConnection? = null
        return try {
            val url = URL(urlText)
            require(url.protocol.equals("https", ignoreCase = true)) { "Разрешены только HTTPS-ссылки" }
            connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                requestMethod = "GET"
            }
            connection.connect()
            require(connection.responseCode in 200..299) { "Сервер вернул HTTP ${connection.responseCode}" }
            val declaredLength = connection.contentLengthLong
            require(declaredLength <= MAX_APK_BYTES) { "APK превышает допустимый размер 128 МБ" }

            val directory = File(context.cacheDir, "radiq-apk").apply { mkdirs() }
            val target = File(directory, "pending.apk")
            val temp = File(directory, "pending.apk.part")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            connection.inputStream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_APK_BYTES) { "APK превышает допустимый размер 128 МБ" }
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = expectedSha256.trim().lowercase()
            require(expected.isEmpty() || expected.matches(Regex("[0-9a-f]{64}"))) { "Некорректный SHA-256" }
            require(expected.isEmpty() || actualHash == expected) { "Контрольная сумма SHA-256 не совпадает" }
            require(total > 0L) { "Получен пустой файл" }
            if (!temp.renameTo(target)) {
                target.delete()
                require(temp.copyTo(target, overwrite = true).length() == total) { "Не удалось сохранить APK" }
                temp.delete()
            }
            JSONObject()
                .put("ok", true)
                .put("message", "APK загружен и проверен")
                .put("size", total)
                .put("sha256", actualHash)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("message", error.message ?: "Ошибка загрузки APK")
        } finally {
            connection?.disconnect()
        }
    }

    @JvmStatic
    fun requestInstall(context: Context): String {
        val apk = File(File(context.cacheDir, "radiq-apk"), "pending.apk")
        if (!apk.isFile || apk.length() <= 0L) return "Сначала загрузите APK"
        return try {
            val process = ProcessBuilder("su", "0", "pm", "install", "-r", apk.absolutePath)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.take(2000)
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                "Установка прервана по тайм-ауту"
            } else if (process.exitValue() == 0 && output.contains("Success", ignoreCase = true)) {
                apk.delete()
                "Установка завершена"
            } else {
                "Ошибка установки: ${output.ifBlank { "нет подробностей" }}"
            }
        } catch (error: Exception) {
            "Не удалось запустить установку: ${error.message ?: "ошибка"}"
        }
    }
}
