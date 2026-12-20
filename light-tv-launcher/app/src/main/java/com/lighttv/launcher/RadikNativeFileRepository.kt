package com.lighttv.launcher

import android.util.Base64
import java.io.File
import java.util.concurrent.TimeUnit

/** Root-backed storage access shared with the existing Safari file portal. */
class RadikNativeFileRepository {
    companion object {
        const val ROOT = "/storage/emulated/0"
        private const val MAX_LIST_BYTES = 1_500_000
        private const val MAX_TEXT_BYTES = 512 * 1024
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun list(path: String): List<RadikNativeFileItem> {
        requireSafePath(path)
        val script = "p=" + quote(path) + "; [ -d \"\$p\" ] || exit 3; cd \"\$p\" || exit 4; " +
            "for e in ./* ./.[!.]* ./..?*; do [ -e \"\$e\" ] || [ -L \"\$e\" ] || continue; " +
            "[ -L \"\$e\" ] && continue; n=\"\${e#./}\"; " +
            "if [ -d \"\$e\" ]; then t=d; s=\$(find \"\$e\" -mindepth 1 -maxdepth 1 2>/dev/null | wc -l); " +
            "else t=f; s=\$(stat -c '%s' \"\$e\" 2>/dev/null); fi; " +
            "m=\$(stat -c '%Y' \"\$e\" 2>/dev/null); " +
            "b=\$(printf '%s' \"\$n\" | base64 | tr -d '\\n'); " +
            "printf 'ENTRY\\t%s\\t%s\\t%s\\t%s\\n' \"\$b\" \"\$t\" \"\${s:-0}\" \"\${m:-0}\"; done"
        val output = runRoot(script, MAX_LIST_BYTES)
            ?: throw IllegalStateException("Нет доступа к каталогу или ROOT не разрешён")
        return output.lineSequence().mapNotNull { line ->
            val fields = line.split('\t')
            if (fields.size < 5 || fields[0] != "ENTRY") return@mapNotNull null
            try {
                val name = String(Base64.decode(fields[1], Base64.DEFAULT), Charsets.UTF_8)
                if (name.isBlank() || name == "." || name == ".." || name.any { it.isISOControl() }) return@mapNotNull null
                val directory = fields[2] == "d"
                RadikNativeFileItem(name, path.trimEnd('/') + "/" + name, directory,
                    fields[3].toLongOrNull() ?: 0L, fields[4].toLongOrNull() ?: 0L)
            } catch (_: Exception) { null }
        }.sortedWith(compareBy<RadikNativeFileItem> { !it.isDirectory }.thenBy { it.name.lowercase() }).take(2000).toList()
    }

    fun readText(path: String): String {
        requireSafePath(path)
        val script = "f=" + quote(path) + "; [ -f \"\$f\" ] || exit 3; head -c " +
            (MAX_TEXT_BYTES + 1) + " \"\$f\""
        val value = runRoot(script, MAX_TEXT_BYTES + 64) ?: throw IllegalStateException("Не удалось прочитать файл")
        if (value.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES) {
            throw IllegalStateException("Файл слишком большой для просмотра (лимит 512 КБ)")
        }
        return value
    }

    fun rename(path: String, newName: String) = RadikWebFileManager.rename(path, newName)
    fun delete(path: String) = RadikWebFileManager.deletePermanently(path)

    private fun requireSafePath(path: String) {
        val root = File(ROOT).canonicalPath
        val candidate = File(path).canonicalPath
        require(candidate == root || candidate.startsWith(root + File.separator)) {
            "Путь вне внутреннего хранилища запрещён"
        }
        require(path.length <= 512 && !path.contains('\u0000') && !path.split('/').contains("..")) {
            "Недопустимый путь"
        }
    }

    private fun runRoot(command: String, maxBytes: Int, timeoutMs: Long = 8000L): String? {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command).redirectErrorStream(true).start()
            val bytes = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var exceeded = false
            while (true) {
                val count = process.inputStream.read(buffer)
                if (count < 0) break
                if (bytes.size() + count > maxBytes) {
                    exceeded = true
                    process.destroyForcibly()
                    break
                }
                bytes.write(buffer, 0, count)
            }
            if (exceeded) null
            else if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                null
            } else if (process.exitValue() == 0) bytes.toString("UTF-8") else null
        } catch (_: Exception) { null }
    }
    /** Copy into a directory, choosing a non-conflicting name. Never overwrite. */
    fun copyUnique(path: String, destination: String): org.json.JSONObject {
        return try {
            requireSafePath(path)
            requireSafePath(destination)
            val src = File(path).canonicalFile
            val dir = File(destination).canonicalFile
            require(src.path != File(ROOT).canonicalPath && src.exists() && dir.isDirectory)
            require(!java.nio.file.Files.isSymbolicLink(File(path).toPath()))
            require(dir != src && !dir.path.startsWith(src.path + "/"))
            val name = src.name
            val dot = if (src.isDirectory) -1 else name.lastIndexOf('.').takeIf { it > 0 } ?: -1
            val stem = if (dot < 0) name else name.substring(0, dot)
            val ext = if (dot < 0) "" else name.substring(dot)
            var target = File(dir, name)
            var n = 1
            while (target.exists() && n <= 999) {
                target = File(dir, "$stem ($n)$ext")
                n++
            }
            require(!target.exists() && target.canonicalFile.parentFile == dir)
            val ok = runRoot("cp -R " + quote(src.path) + " " + quote(target.path), MAX_LIST_BYTES, 120000L) != null
            org.json.JSONObject().put("ok", ok).put("message", if (ok) "Скопировано: " + target.name else "Ошибка копирования; проверьте папку назначения")
        } catch (_: Exception) {
            org.json.JSONObject().put("ok", false).put("message", "Недопустимый путь или нет доступа")
        }
    }

}
