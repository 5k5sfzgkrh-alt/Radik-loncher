package com.lighttv.launcher

import java.util.concurrent.TimeUnit

/**
 * Sends text to the currently focused Android view through the system input command.
 * Uses an argument-safe ProcessBuilder invocation; no shell interpolation is used.
 */
object RadiqKeyboardService {
    @JvmStatic
    fun submitRemoteText(value: String): Boolean {
        if (value.isEmpty() || value.length > 80) return false
        if (!value.matches(Regex("[\\p{L}\\p{N} _.,!?@:+-]+"))) return false
        val encoded = value.replace("%", "%25").replace(" ", "%s")
        return try {
            val process = ProcessBuilder("su", "0", "input", "text", encoded)
                .redirectErrorStream(true)
                .start()
            val finished = process.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                false
            } else {
                process.exitValue() == 0
            }
        } catch (_: Exception) {
            false
        }
    }
}
