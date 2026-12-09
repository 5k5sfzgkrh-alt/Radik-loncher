package com.lighttv.launcher

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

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

    /**
     * Stage a user-selected APK in Radik-owned cache before handing it to Android.
     *
     * The TV file manager can enumerate protected/shared-storage paths through ROOT,
     * while this app process may not be allowed to read those same files under scoped
     * storage. Copying through a root pipe avoids passing an unreadable original path
     * to PackageManager/FileProvider. The original user file is never modified.
     */
    fun requestInstallFile(context: Context, candidate: File, onResult: (String) -> Unit) {
        val appContext = context.applicationContext
        Thread {
            val result = try {
                val file = candidate.canonicalFile
                val externalRoot = Environment.getExternalStorageDirectory().canonicalFile.path
                if (!file.path.startsWith(externalRoot + File.separator) || !file.isFile ||
                    !file.name.endsWith(".apk", true)) {
                    throw IllegalArgumentException("APK должен находиться в пользовательском хранилище телевизора")
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    !appContext.packageManager.canRequestPackageInstalls()) {
                    val settings = Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + appContext.packageName)
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    appContext.startActivity(settings)
                    "Разреши Radik устанавливать приложения, затем снова выбери APK в проводнике."
                } else {
                    val staged = stageApkForInstall(appContext, file)

                    // Preflight signature comparison is useful when Android's archive
                    // parser can read the staged APK. If it cannot, do not reject a
                    // potentially valid APK here: Android's own installer remains the
                    // authoritative parser and always enforces signing compatibility.
                    val packageInfo = try { readApkPackageInfo(appContext, staged) } catch (_: Exception) { null }
                    if (packageInfo != null) {
                        val signers = signerDigests(packageInfo)
                        if (signers.isNotEmpty() &&
                            installedSignerMatch(appContext, packageInfo.packageName, signers) == false) {
                            throw SecurityException("Подпись APK отличается от установленного приложения. Установка поверх запрещена.")
                        }
                    }

                    val uri = FileProvider.getUriForFile(
                        appContext, appContext.packageName + ".fileprovider", staged
                    )
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        clipData = ClipData.newUri(appContext.contentResolver, "APK", uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    appContext.startActivity(intent)
                    "APK подготовлен в хранилище Radik и передан системному установщику Android. Подтверди установку на телевизоре."
                }
            } catch (error: Exception) {
                "Не удалось подготовить APK для установки: " + (error.message ?: "неизвестная ошибка")
            }
            Handler(Looper.getMainLooper()).post { onResult(result) }
        }.start()
    }

    /**
     * Copy the APK into app-owned cache. Try normal access first, then stream it
     * through su for devices where the file manager can list a file but scoped
     * storage prevents the app process from reading it.
     */
    private fun stageApkForInstall(context: Context, source: File): File {
        val directory = File(context.cacheDir, "installer")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Не удалось создать временную папку установщика")
        }
        val safeName = source.name.replace(Regex("[^A-Za-z0-9._-]"), "_").take(100)
        val staged = File(directory, "radik-${System.currentTimeMillis()}-${safeName}")
        val temporary = File(directory, staged.name + ".part")
        try {
            try {
                FileInputStream(source).use { input ->
                    FileOutputStream(temporary).use { output ->
                        copyApkBytes(input, output)
                        output.fd.sync()
                    }
                }
            } catch (directError: Exception) {
                temporary.delete()
                copyApkThroughRoot(source, temporary)
            }
            if (temporary.length() < 8L || !isZipApk(temporary)) {
                throw IOException("Файл пустой, повреждён или не является APK")
            }
            if (!temporary.renameTo(staged)) throw IOException("Не удалось завершить подготовку APK")
            return staged
        } finally {
            try { temporary.delete() } catch (_: Exception) { }
        }
    }

    // 0.3.23: root-copy uses the TV's su 0 syntax and validates the complete byte stream.
    private fun copyApkThroughRoot(source: File, destination: File) {
        val expectedBytes = source.length()
        if (expectedBytes !in 8L..MAX_APK_BYTES) {
            throw IOException("Размер выбранного APK недопустим")
        }
        // Use the same explicit root-user syntax as the working TV terminal:
        // su 0 sh -c. The previous su -c form was rejected by this device's su.
        val command = "cat -- ${shellQuote(source.absolutePath)}"
        val process = ProcessBuilder("su", "0", "sh", "-c", command).start()
        val errorText = StringBuilder()
        val errorReader = Thread {
            try {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(errorText) {
                            if (errorText.length < 2048) errorText.append(line).append('\n')
                        }
                    }
                }
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }
        var copiedBytes = 0L
        try {
            process.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        copiedBytes += count
                        if (copiedBytes > MAX_APK_BYTES) {
                            process.destroyForcibly()
                            throw IOException("APK превышает лимит 250 МБ")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw IOException("Превышено время копирования APK")
            }
            errorReader.join(1000)
            if (process.exitValue() != 0) {
                val detail = synchronized(errorText) { errorText.toString().trim() }
                throw IOException("ROOT не смог прочитать выбранный APK" +
                    if (detail.isBlank()) "" else ": " + detail.take(240))
            }
            if (copiedBytes != expectedBytes || destination.length() != expectedBytes) {
                throw IOException("APK скопирован не полностью: ${copiedBytes} из ${expectedBytes} байт")
            }
        } catch (error: Exception) {
            try { destination.delete() } catch (_: Exception) { }
            throw error
        } finally {
            try { process.errorStream.close() } catch (_: Exception) { }
            if (process.isAlive) process.destroyForcibly()
        }
    }

    private fun copyApkBytes(input: java.io.InputStream, output: java.io.OutputStream) {
        val buffer = ByteArray(128 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_APK_BYTES) throw IOException("APK превышает лимит 250 МБ")
            output.write(buffer, 0, count)
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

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
