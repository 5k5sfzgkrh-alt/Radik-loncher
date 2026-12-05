package com.lighttv.launcher

import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Conservative ZRAM setup for low-memory Android TV devices.
 *
 * The manager never disables swap that contains pages. A non-500 MiB active
 * device is resized only when swap usage is zero and MemAvailable is at least
 * 200 MiB. Otherwise the current kernel configuration is preserved.
 */
object RadikZramManager {
    private const val TAG = "RadikZram"
    private const val TARGET_BYTES = 524288000L // 500 MiB

    private val configureScript = """
        set -u
        Z=/sys/block/zram0
        if [ ! -e /sys/block/zram0/disksize ]; then
            echo "SKIP: zram0 is not present"
            exit 0
        fi
        DEV=/dev/block/zram0
        if [ ! -b /dev/block/zram0 ]; then DEV=/dev/zram0; fi
        if [ ! -b "$DEV" ]; then
            echo "SKIP: zram block device node is missing"
            exit 0
        fi
        SIZE=$(cat /sys/block/zram0/disksize 2>/dev/null || echo 0)
        ACTIVE=0
        if grep -qE '(^|/)zram0[[:space:]]' /proc/swaps; then ACTIVE=1; fi
        if [ "$ACTIVE" = 1 ] && [ "$SIZE" = "524288000" ]; then
            echo "OK: 500 MiB ZRAM is already active; leaving it unchanged"
            exit 0
        fi
        if [ "$ACTIVE" = 1 ]; then
            USED=$(awk '$1 ~ /zram0/ {print $4}' /proc/swaps)
            AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
            USED=${USED:-0}
            AVAIL=${AVAIL:-0}
            if [ "$USED" -gt 0 ] || [ "$AVAIL" -lt 204800 ]; then
                echo "SKIP: active ZRAM is in use or free memory is below 200 MiB; preserving current configuration"
                exit 0
            fi
            if ! swapoff "$DEV"; then
                echo "SKIP: swapoff failed; preserving current configuration"
                exit 0
            fi
        fi
        if [ "$(cat /sys/block/zram0/disksize 2>/dev/null || echo 0)" -ne 0 ]; then
            echo 1 > /sys/block/zram0/reset || exit 1
        fi
        ALGS=$(cat /sys/block/zram0/comp_algorithm 2>/dev/null || echo "")
        if echo " $ALGS " | grep -q ' lz4 '; then
            echo lz4 > /sys/block/zram0/comp_algorithm
            SELECTED=lz4
        elif echo " $ALGS " | grep -q ' lzo-rle '; then
            echo lzo-rle > /sys/block/zram0/comp_algorithm
            SELECTED=lzo-rle
        elif echo " $ALGS " | grep -q ' lzo '; then
            echo lzo > /sys/block/zram0/comp_algorithm
            SELECTED=lzo
        else
            echo "SKIP: no supported low-overhead compression algorithm found"
            exit 0
        fi
        if ! command -v mkswap >/dev/null 2>&1 || ! command -v swapon >/dev/null 2>&1; then
            echo "SKIP: mkswap or swapon is unavailable"
            exit 0
        fi
        echo 524288000 > /sys/block/zram0/disksize || exit 1
        mkswap "$DEV" >/dev/null 2>&1 || exit 1
        swapon -p 100 "$DEV" || exit 1
        echo "OK: configured 500 MiB ZRAM; algorithm=$SELECTED; priority=100"
    """.trimIndent()

    private val statusScript = """
        if [ ! -e /sys/block/zram0/disksize ]; then
            echo "ZRAM: устройство zram0 не найдено"
            exit 0
        fi
        echo "Размер (байт):"
        cat /sys/block/zram0/disksize
        echo "Алгоритмы (активный в скобках):"
        cat /sys/block/zram0/comp_algorithm 2>/dev/null
        echo "Статистика mm_stat:"
        cat /sys/block/zram0/mm_stat 2>/dev/null
        echo "Активная подкачка:"
        cat /proc/swaps
        echo "Доступная RAM:"
        grep '^MemAvailable:' /proc/meminfo
    """.trimIndent()

    fun configureAtBoot() {
        Thread({
            val result = runRoot(configureScript)
            Log.i(TAG, result ?: "ZRAM setup could not run (root unavailable or timeout)")
        }, "radik-zram-init").apply { isDaemon = true }.start()
    }

    fun readStatus(): String? = runRoot(statusScript)

    private fun runRoot(script: String): String? {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", script)
                .redirectErrorStream(true)
                .start()
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                return "ZRAM command timed out"
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            if (process.exitValue() == 0) output else "ZRAM command failed: $output"
        } catch (e: Exception) {
            Log.e(TAG, "Root command failed", e)
            null
        }
    }
}
