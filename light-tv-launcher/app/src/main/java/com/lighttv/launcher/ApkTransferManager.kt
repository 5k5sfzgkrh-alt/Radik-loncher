package com.lighttv.launcher

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/** HTTPS-only APK download, hash/signature inspection, and explicit installer hand-off. */
object ApkTransferManager {
    private const val MAX_APK_BYTES = 250L * 1024L * 1024L
    private const val MAX_REDIRECTS = 5
    private const val PREFS = "radik_apk_transfer"
    private const val LATEST_FILE = "latest_file"

    fun download(context: Context, source: String, expectedSha256: String): JSONObject {
        var temporary: File? = null
        try {
            var currentUrl = validateHttpsUrl(source)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(LATEST_FILE).putBoolean("signer_mismatch", false).apply()
            val baseDirectory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.cacheDir, "installer")
            val directory = File(baseDirectory, "Радик")
            if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("Не удалось создать папку загрузок Радик")
            val output = File(directory, "Радик-" + System.currentTimeMillis() + ".apk")
            val tempFile = File(directory, output.name + ".part")
            temporary = tempFile
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var connection: HttpURLConnection? = null
            try {
                var redirects = 0
                while (true) {
                    currentUrl = validateHttpsUrl(currentUrl.toString())
                    connection = (currentUrl.openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = false
                        connectTimeout = 15000
                        readTimeout = 30000
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "РадикLauncher/2.16 APKTransfer")
                        setRequestProperty("Accept", "application/vnd.android.package-archive, application/octet-stream;q=0.9")
                    }
                    val code = connection.responseCode
                    if (code in 300..399) {
                        val location = connection.getHeaderField("Location") ?: throw IllegalArgumentException("Перенаправление без адреса")
                        if (++redirects > MAX_REDIRECTS) throw IllegalArgumentException("Слишком много перенаправлений")
                        val next = URL(currentUrl, location)
                        if (!next.protocol.equals("https", true)) throw IllegalArgumentException("Запрещён переход с HTTPS на HTTP")
                        connection.disconnect()
                        connection = null
                        currentUrl = next
                        continue
                    }
                    if (code !in 200..299) throw IllegalStateException("Сервер загрузки ответил HTTP " + code)
                    val declared = connection.getHeaderFieldLong("Content-Length", -1L)
                    if (declared > MAX_APK_BYTES) throw IllegalArgumentException("APK превышает лимит 250 МБ")
                    connection.inputStream.use { input ->
                        FileOutputStream(tempFile).use { outputStream ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total > MAX_APK_BYTES) throw IllegalArgumentException("APK превышает лимит 250 МБ")
                                digest.update(buffer, 0, count)
                                outputStream.write(buffer, 0, count)
                            }
                            outputStream.fd.sync()
                        }
                    }
                    break
                }
            } finally {
                connection?.disconnect()
            }
            if (total < 8L || !isZipApk(tempFile)) throw IllegalArgumentException("Файл не похож на APK")
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            val expected = expectedSha256.trim().lowercase(Locale.US)
            if (expected.isNotEmpty()) {
                if (!expected.matches(Regex("[0-9a-f]{64}"))) throw IllegalArgumentException("SHA-256 должен содержать ровно 64 шестнадцатеричных символа")
                if (actualHash != expected) throw SecurityException("SHA-256 не совпал: файл отклонён")
            }
            val packageInfo = readApkPackageInfo(context, tempFile)
                ?: throw IllegalArgumentException("Android не распознал APK или его подпись")
            val signerDigests = signerDigests(packageInfo)
            if (signerDigests.isEmpty()) throw SecurityException("Не удалось прочитать сертификат подписи APK")
            val installedMatch = installedSignerMatch(context, packageInfo.packageName, signerDigests)
            if (output.exists() && !output.delete()) throw IllegalStateException("Не удалось заменить предыдущий APK")
            if (!tempFile.renameTo(output)) throw IllegalStateException("Не удалось завершить сохранение APK")
            temporary = null
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(LATEST_FILE, output.absolutePath)
                .putString("latest_sha256", actualHash)
                .putString("latest_package", packageInfo.packageName)
                .putBoolean("signer_mismatch", installedMatch == false)
                .apply()
            return JSONObject()
                .put("ok", true)
                .put("file", output.name)
                .put("size", total)
                .put("sha256", actualHash)
                .put("packageName", packageInfo.packageName)
                .put("signerSha256", signerDigests.joinToString(","))
                .put("installedSignerMatch", installedMatch)
                .put("installAllowed", installedMatch != false)
                .put("message", if (installedMatch == true) "Подпись совпадает с установленным приложением" else if (installedMatch == false) "Подпись отличается от установленного приложения с таким package name" else "Подпись прочитана; установленного приложения для сравнения нет")
        } catch (error: Exception) {
            return JSONObject().put("ok", false).put("message", error.message ?: "Ошибка загрузки или проверки APK")
        } finally {
            try { temporary?.delete() } catch (_: Exception) { }
        }
    }

    /** Receives the raw APK bytes sent from the paired iPhone over the local network. */
    fun receiveUpload(context: Context, input: java.io.InputStream, length: Long, originalName: String): JSONObject {
        var temporary: File? = null
        try {
            if (length !in 8L..MAX_APK_BYTES) throw IllegalArgumentException("Размер APK должен быть не более 250 МБ")
            val safeName = originalName.substringAfterLast('/').substringAfterLast('\\')
                .replace(Regex("[^A-Za-z0-9._-]"), "_").take(100).ifBlank { "received.apk" }
            if (!safeName.endsWith(".apk", true)) throw IllegalArgumentException("Выбранный файл должен иметь расширение .apk")
            val baseDirectory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.cacheDir, "installer")
            val directory = File(baseDirectory, "Радик")
            if (!directory.exists() && !directory.mkdirs()) throw IllegalStateException("Не удалось создать папку Радик")
            val output = File(directory, "Радик-" + System.currentTimeMillis() + "-" + safeName)
            val temp = File(directory, output.name + ".part")
            temporary = temp
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileOutputStream(temp).use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (total < length) {
                    val count = input.read(buffer, 0, minOf(buffer.size.toLong(), length - total).toInt())
                    if (count < 0) throw IllegalArgumentException("Передача оборвалась: получено $total из $length байт")
                    total += count
                    digest.update(buffer, 0, count)
                    stream.write(buffer, 0, count)
                }
                stream.fd.sync()
            }
            if (total != length || !isZipApk(temp)) throw IllegalArgumentException("Файл повреждён или не является APK")
            val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
            val packageInfo = readApkPackageInfo(context, temp) ?: throw IllegalArgumentException("Android не распознал APK или его подпись")
            val signerDigests = signerDigests(packageInfo)
            if (signerDigests.isEmpty()) throw SecurityException("Не удалось прочитать сертификат подписи APK")
            val installedMatch = installedSignerMatch(context, packageInfo.packageName, signerDigests)
            if (output.exists() && !output.delete()) throw IllegalStateException("Не удалось заменить файл")
            if (!temp.renameTo(output)) throw IllegalStateException("Не удалось сохранить APK")
            temporary = null
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(LATEST_FILE, output.absolutePath)
                .putString("latest_sha256", actualHash)
                .putString("latest_package", packageInfo.packageName)
                .putBoolean("signer_mismatch", installedMatch == false)
                .apply()
            return JSONObject().put("ok", true).put("file", output.name).put("size", total)
                .put("sha256", actualHash).put("packageName", packageInfo.packageName)
                .put("signerSha256", signerDigests.joinToString(","))
                .put("installedSignerMatch", installedMatch).put("installAllowed", installedMatch != false)
                .put("message", if (installedMatch == true) "Подпись совпадает" else if (installedMatch == false) "Подпись отличается: установка поверх заблокирована" else "Подпись прочитана")
        } catch (error: Exception) {
            return JSONObject().put("ok", false).put("message", error.message ?: "Ошибка приёма APK")
        } finally {
            try { temporary?.delete() } catch (_: Exception) { }
        }
    }

    /** Install a user-selected APK from the TV file manager through Android's package installer. */
    fun requestInstallFile(context: Context, candidate: File): String {
        return try {
            val file = candidate.canonicalFile
            val externalRoot = Environment.getExternalStorageDirectory().canonicalFile.path
            if (!file.path.startsWith(externalRoot + File.separator) || !file.isFile ||
                !file.name.endsWith(".apk", true)) {
                return "APK должен находиться в пользовательском хранилище телевизора"
            }
            val packageInfo = readApkPackageInfo(context, file)
                ?: return "Android не распознал APK или его подпись"
            val signers = signerDigests(packageInfo)
            if (signers.isEmpty()) return "Не удалось проверить подпись APK"
            if (installedSignerMatch(context, packageInfo.packageName, signers) == false) {
                return "Подпись APK отличается от установленного приложения. Установка поверх запрещена."
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                val settings = Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.packageName)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(settings)
                return "Разреши Radik устанавливать приложения, затем снова выбери APK в проводнике."
            }
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Открыт системный установщик Android. Подтверди установку на телевизоре."
        } catch (error: Exception) {
            "Не удалось открыть установщик: " + (error.message ?: "неизвестная ошибка")
        }
    }

    /** Called only after the user presses the separate Install button in the remote UI. */
    fun requestInstall(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean("signer_mismatch", false)) return "Установленное приложение имеет другую подпись. Установка поверх запрещена."
        val path = prefs.getString(LATEST_FILE, null) ?: return "Сначала скачай APK"
        val file = try { File(path).canonicalFile } catch (_: Exception) { return "Путь к APK недействителен" }
        val allowedRoot = try {
            File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.cacheDir, "installer"), "Радик").canonicalFile
        } catch (_: Exception) { return "Папка APK недоступна" }
        if (!file.path.startsWith(allowedRoot.path + File.separator) || !file.isFile || !file.name.endsWith(".apk", true)) {
            return "APK не найден в папке Радик"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            val settings = Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(settings)
            return "Открыл настройки. Разреши Радик устанавливать приложения, затем нажми «Установить» ещё раз."
        }
        return try {
            val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Открыт системный установщик Android. Подтверди установку на телевизоре."
        } catch (error: Exception) {
            "Не удалось открыть установщик: " + (error.message ?: "неизвестная ошибка")
        }
    }

    private fun validateHttpsUrl(raw: String): URL {
        if (raw.length !in 12..4096 || raw.any { it.code > 127 }) throw IllegalArgumentException("Нужна прямая HTTPS-ссылка в формате ASCII (домен IDN — в punycode)")
        val url = URL(raw.trim())
        if (!url.protocol.equals("https", true) || url.userInfo != null) throw IllegalArgumentException("Разрешены только прямые HTTPS-ссылки")
        if (url.port != -1 && url.port != 443) throw IllegalArgumentException("Разрешён только HTTPS-порт 443")
        val host = url.host.lowercase(Locale.US).trimEnd('.')
        if (host.isBlank() || host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) {
            throw IllegalArgumentException("Локальные адреса запрещены")
        }
        val addresses = InetAddress.getAllByName(host)
        if (addresses.isEmpty() || addresses.any { address ->
                address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
                    address.isSiteLocalAddress || address.isMulticastAddress
            }) throw IllegalArgumentException("Ссылка ведёт на локальный или частный адрес")
        return url
    }

    private fun isZipApk(file: File): Boolean {
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(4)
                input.read(header) == 4 && header[0] == 0x50.toByte() &&
                    header[1] == 0x4b.toByte() && header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
            }
        } catch (_: Exception) { false }
    }

    @Suppress("DEPRECATION")
    private fun readApkPackageInfo(context: Context, file: File): android.content.pm.PackageInfo? {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        return context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)
    }

    @Suppress("DEPRECATION")
    private fun signerDigests(info: android.content.pm.PackageInfo): Set<String> {
        val signatures = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
            ?: return emptySet()
        return signatures.mapNotNull { signature ->
            try {
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                    .joinToString("") { "%02x".format(it) }
            } catch (_: Exception) { null }
        }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun installedSignerMatch(context: Context, packageName: String, downloaded: Set<String>): Boolean? {
        return try {
            val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
            val installed = context.packageManager.getPackageInfo(packageName, flags)
            val installedSigners = signerDigests(installed)
            installedSigners.isNotEmpty() && installedSigners == downloaded
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }
}
