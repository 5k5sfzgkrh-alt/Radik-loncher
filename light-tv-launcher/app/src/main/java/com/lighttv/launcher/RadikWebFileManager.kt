package com.lighttv.launcher

import android.util.Base64
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * File operations for the paired Safari remote.
 *
 * Uploads use one persistent root-owned cat process per file. Safari sends larger
 * Base64 chunks; Android decodes each chunk once and streams the raw bytes directly
 * into the process stdin. This avoids starting su/base64 for every tiny chunk and
 * avoids building a second encoded shell command for every write.
 */
object RadikWebFileManager {
    private const val STORAGE_ROOT = "/storage/emulated/0"
    private const val MAX_UPLOAD_BYTES = 128L * 1024L * 1024L
    private const val MAX_CHUNK_BYTES = 256 * 1024
    private const val UPLOAD_BUFFER_BYTES = 256 * 1024
    private val uploads = ConcurrentHashMap<String, UploadSession>()

    private data class UploadSession(
        val temp: File,
        val target: File,
        val expectedBytes: Long,
        val process: Process,
        val output: BufferedOutputStream,
        @Volatile var writtenBytes: Long = 0L,
        val createdAt: Long = System.currentTimeMillis()
    )

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun root(command: String, timeoutMs: Long = 5000L): Boolean {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command)
                .redirectErrorStream(true).start()
            val output = process.inputStream
            val drain = Thread { try { val buffer = ByteArray(1024); while (output.read(buffer) >= 0) { } } catch (_: Exception) { } }
                .apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            drain.join(100)
            finished && process.exitValue() == 0
        } catch (_: Exception) { false }
    }

    private fun safeName(value: String): Boolean =
        value.length in 1..128 && value != "." && value != ".." &&
            value.none { it == '/' || it == '\\' || it.isISOControl() }

    private fun insideStorage(file: File): Boolean {
        val root = File(STORAGE_ROOT).canonicalFile.path
        val path = file.canonicalFile.path
        return path == root || path.startsWith(root + File.separator)
    }

    private fun existing(raw: String): File? {
        if (raw.length !in 2..512 || raw.any { it.isISOControl() }) return null
        return try {
            val file = File(raw)
            if (!file.exists() || !insideStorage(file) || java.nio.file.Files.isSymbolicLink(file.toPath())) null else file.canonicalFile
        } catch (_: Exception) { null }
    }

    private fun target(parentRaw: String, name: String): File? {
        if (!safeName(name)) return null
        val parent = existing(parentRaw) ?: return null
        if (!parent.isDirectory) return null
        val result = File(parent, name)
        return try {
            if (!insideStorage(result) || result.exists()) null else result
        } catch (_: Exception) { null }
    }

    fun createFolder(parentPath: String, name: String): JSONObject {
        val folder = target(parentPath, name) ?: return error("Папка недоступна или имя занято")
        val ok = root("mkdir " + quote(folder.path))
        return result(ok, if (ok) "Папка создана" else "Не удалось создать папку")
    }

    fun rename(path: String, newName: String): JSONObject {
        val source = existing(path) ?: return error("Файл недоступен")
        if (source.path == File(STORAGE_ROOT).canonicalPath) return error("Корневую папку переименовывать нельзя")
        val destination = target(source.parentFile?.path ?: return error("Недопустимый путь"), newName)
            ?: return error("Новое имя недопустимо или уже занято")
        val ok = root("mv " + quote(source.path) + " " + quote(destination.path))
        return result(ok, if (ok) "Переименовано" else "Не удалось переименовать")
    }

    fun move(path: String, destinationDirectory: String): JSONObject {
        val source = existing(path) ?: return error("Источник недоступен")
        val destinationParent = existing(destinationDirectory) ?: return error("Папка назначения недоступна")
        if (!destinationParent.isDirectory || source.path == File(STORAGE_ROOT).canonicalPath ||
            destinationParent.path == source.path || destinationParent.path.startsWith(source.path + File.separator)) {
            return error("Недопустимое перемещение")
        }
        val destination = File(destinationParent, source.name)
        if (destination.exists() || !insideStorage(destination)) return error("Файл с таким именем уже существует")
        val ok = root("mv " + quote(source.path) + " " + quote(destination.path))
        return result(ok, if (ok) "Перемещено" else "Не удалось переместить")
    }

    fun copy(path: String, destinationDirectory: String): JSONObject {
        val source = existing(path) ?: return error("Источник недоступен")
        val destinationParent = existing(destinationDirectory) ?: return error("Папка назначения недоступна")
        if (!destinationParent.isDirectory || destinationParent.path == source.path ||
            destinationParent.path.startsWith(source.path + File.separator)) return error("Недопустимое копирование")
        val destination = File(destinationParent, source.name)
        if (destination.exists() || !insideStorage(destination)) return error("Файл с таким именем уже существует")
        val ok = root("cp -R " + quote(source.path) + " " + quote(destination.path), 30_000L)
        return result(ok, if (ok) "Копия создана" else "Не удалось скопировать")
    }

    /** Move to a recoverable hidden folder instead of permanently deleting. */
    fun moveToTrash(path: String): JSONObject {
        val source = existing(path) ?: return error("Файл недоступен")
        if (source.path == File(STORAGE_ROOT).canonicalPath) return error("Нельзя переместить корневую папку")
        val trash = File(STORAGE_ROOT, ".RadikTrash")
        val destination = File(trash, System.currentTimeMillis().toString() + "_" + source.name)
        val ok = root("mkdir -p " + quote(trash.path) + " && mv " + quote(source.path) + " " + quote(destination.path))
        return result(ok, if (ok) "Перемещено в корзину Radik" else "Не удалось переместить в корзину")
    }

    @Synchronized fun beginUpload(parentPath: String, name: String, expectedBytes: Long): JSONObject {
        expireUploads()
        if (expectedBytes !in 1..MAX_UPLOAD_BYTES) return error("Размер файла должен быть не более 128 МБ")
        if (uploads.size >= 2) return error("Уже выполняются две загрузки")
        val destination = target(parentPath, name) ?: return error("Папка недоступна или файл с таким именем уже существует")
        if (destination.parentFile.usableSpace < expectedBytes + (8L * 1024L * 1024L)) {
            return error("Недостаточно свободного места для загрузки")
        }
        val id = ByteArray(12).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }
        val temp = File(destination.parentFile, ".radik-upload-$id.part")
        val process = try {
            ProcessBuilder("su", "0", "sh", "-c", "cat > " + quote(temp.path))
                .redirectOutput(ProcessBuilder.Redirect.to(File("/dev/null")))
                .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                .start()
        } catch (_: Exception) {
            return error("Не удалось открыть быстрый поток записи")
        }
        if (!process.isAlive) {
            process.destroy()
            return error("Не удалось запустить поток записи с ROOT")
        }
        uploads[id] = UploadSession(
            temp = temp,
            target = destination,
            expectedBytes = expectedBytes,
            process = process,
            output = BufferedOutputStream(process.outputStream, UPLOAD_BUFFER_BYTES)
        )
        return JSONObject().put("ok", true).put("uploadId", id).put("chunkBytes", MAX_CHUNK_BYTES)
    }

    @Synchronized fun appendUploadChunk(id: String, encoded: String): JSONObject {
        val session = uploads[id] ?: return error("Загрузка не найдена или истекла")
        if (encoded.length !in 4..(MAX_CHUNK_BYTES * 4 / 3 + 16)) return error("Некорректный размер блока")
        val bytes = try { Base64.decode(encoded, Base64.DEFAULT) } catch (_: Exception) { return error("Некорректные данные блока") }
        if (bytes.isEmpty() || bytes.size > MAX_CHUNK_BYTES || session.writtenBytes + bytes.size > session.expectedBytes) {
            return error("Превышен допустимый размер блока")
        }
        if (!session.process.isAlive) {
            uploads.remove(id)
            return error("Поток записи завершился преждевременно")
        }
        return try {
            session.output.write(bytes)
            session.output.flush()
            session.writtenBytes += bytes.size
            JSONObject().put("ok", true).put("writtenBytes", session.writtenBytes)
        } catch (_: Exception) {
            cancelUpload(id)
            error("Ошибка потоковой записи файла")
        }
    }

    @Synchronized fun finishUpload(id: String): JSONObject {
        val session = uploads[id] ?: return error("Загрузка не найдена или истекла")
        if (session.writtenBytes != session.expectedBytes) return error("Файл загружен не полностью")
        return try {
            session.output.close()
            if (!session.process.waitFor(20, TimeUnit.SECONDS)) {
                session.process.destroyForcibly()
                uploads.remove(id)
                root("rm -f " + quote(session.temp.path))
                return error("Истекло время завершения записи")
            }
            if (session.process.exitValue() != 0 || !session.temp.isFile || session.temp.length() != session.expectedBytes) {
                uploads.remove(id)
                root("rm -f " + quote(session.temp.path))
                return error("Записанный файл не прошёл проверку размера")
            }
            if (session.target.exists()) {
                uploads.remove(id)
                root("rm -f " + quote(session.temp.path))
                return error("Файл с таким именем уже появился")
            }
            val ok = root("mv " + quote(session.temp.path) + " " + quote(session.target.path))
            if (ok) uploads.remove(id)
            else root("rm -f " + quote(session.temp.path))
            result(ok, if (ok) "Файл загружен" else "Не удалось завершить загрузку")
        } catch (_: Exception) {
            uploads.remove(id)
            try { session.process.destroyForcibly() } catch (_: Exception) { }
            root("rm -f " + quote(session.temp.path))
            error("Не удалось завершить потоковую запись")
        }
    }

    @Synchronized fun cancelUpload(id: String) {
        val session = uploads.remove(id) ?: return
        try { session.output.close() } catch (_: Exception) { }
        try {
            if (!session.process.waitFor(250, TimeUnit.MILLISECONDS)) session.process.destroyForcibly()
        } catch (_: Exception) { session.process.destroyForcibly() }
        root("rm -f " + quote(session.temp.path))
    }

    @Synchronized fun clearPendingUploads() {
        uploads.keys.toList().forEach { cancelUpload(it) }
    }

    private fun expireUploads() {
        val now = System.currentTimeMillis()
        uploads.entries.toList().forEach { entry ->
            if (now - entry.value.createdAt > 10 * 60 * 1000L) cancelUpload(entry.key)
        }
    }

    private fun error(message: String) = JSONObject().put("ok", false).put("message", message)
    private fun result(ok: Boolean, message: String) = JSONObject().put("ok", ok).put("message", message)
}
