package com.lighttv.launcher

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Read-only stream provider for user files which the launcher can enumerate through ROOT
 * but which Android's scoped-storage rules may hide from the app UID.
 */
class RootFileProvider : ContentProvider() {
    private data class Grant(val path: String, val expiresAt: Long)

    companion object {
        private val grants = ConcurrentHashMap<String, Grant>()
        private val random = SecureRandom()

        /** Create a per-file, short-lived URI grant. The opaque path token prevents a
         * recipient from changing a query parameter to read a different file. */
        fun createUri(context: android.content.Context, source: File): Uri {
            val file = source.canonicalFile
            val root = File("/storage/emulated/0").canonicalFile
            require(file.path.startsWith(root.path + File.separator)) { "Outside user storage" }
            val now = System.currentTimeMillis()
            grants.entries.removeIf { it.value.expiresAt < now }
            val tokenBytes = ByteArray(24).also { random.nextBytes(it) }
            val token = tokenBytes.joinToString("") { "%02x".format(it) }
            grants[token] = Grant(file.path, now + 10 * 60 * 1000L)
            return Uri.Builder().scheme("content")
                .authority("${context.packageName}.rootfiles")
                .appendPath("open").appendPath(token).build()
        }
    }

    override fun onCreate(): Boolean = true

    private fun resolve(uri: Uri): File {
        val token = uri.lastPathSegment ?: throw FileNotFoundException("Missing file token")
        val grant = grants[token] ?: throw FileNotFoundException("File access expired")
        if (grant.expiresAt < System.currentTimeMillis()) {
            grants.remove(token)
            throw FileNotFoundException("File access expired")
        }
        val file = try { File(grant.path).canonicalFile } catch (_: Exception) {
            throw FileNotFoundException("Invalid file path")
        }
        val root = File("/storage/emulated/0").canonicalFile
        if (!file.path.startsWith(root.path + File.separator)) throw FileNotFoundException("Outside user storage")
        return file
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    override fun getType(uri: Uri): String? {
        val extension = resolve(uri).extension.lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val file = resolve(uri)
        val columns = projection?.map { it }?.toTypedArray()
            ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(columns)
        cursor.addRow(columns.map { column ->
            when (column) {
                OpenableColumns.DISPLAY_NAME -> file.name
                OpenableColumns.SIZE -> file.length()
                else -> null
            }
        })
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("Read-only provider")
        val file = resolve(uri)
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        Thread({
            var process: Process? = null
            try {
                val started = ProcessBuilder("su", "0", "sh", "-c", "cat -- " + quote(file.path))
                    .redirectError(ProcessBuilder.Redirect.to(File("/dev/null")))
                    .start()
                process = started
                ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { output ->
                    started.inputStream.use { input -> input.copyTo(output, 32 * 1024) }
                }
                started.waitFor(30, TimeUnit.MINUTES)
            } catch (_: Exception) {
                try { writeEnd.close() } catch (_: Exception) { }
            } finally {
                try { process?.destroy() } catch (_: Exception) { }
            }
        }, "radik-root-file-stream").apply {
            isDaemon = true
            start()
        }
        return readEnd
    }

    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
}
