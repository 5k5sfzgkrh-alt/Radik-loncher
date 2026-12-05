package com.lighttv.launcher

import android.util.Log
import java.util.concurrent.TimeUnit

/** Conservative boot-time ZRAM setup: an active swap device is never resized or disabled. */
object RadikZramManager {
    private const val TAG = "RadikZram"
    private const val TARGET_BYTES = 524288000L // 500 MiB

    private val configureScript = """
        set -u
        Z=/sys/block/zram0
        [ -e "${'Z/disksize" ] || { echo "SKIP: zram0 is absent"; exit 0; }
        DEV=/dev/block/zram0
        [ -b "$DEV" ] || DEV=/dev/zram0
        [ -b "$DEV" ] || { echo "SKIP: zram block node is absent"; exit 0; }

        if grep -qE '(^|/)zram0[[:space:]]' /proc/swaps; then
            CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/disksize" ] || { echo "SKIP: zram0 is absent"; exit 0; }
        DEV=/dev/block/zram0
        [ -b "${'DEV" ] || DEV=/dev/zram0
        [ -b "$DEV" ] || { echo "SKIP: zram block node is absent"; exit 0; }

        if grep -qE '(^|/)zram0[[:space:]]' /proc/swaps; then
            CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}DEV" ] || DEV=/dev/zram0
        [ -b "${'DEV" ] || { echo "SKIP: zram block node is absent"; exit 0; }

        if grep -qE '(^|/)zram0[[:space:]]' /proc/swaps; then
            CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}DEV" ] || { echo "SKIP: zram block node is absent"; exit 0; }

        if grep -qE '(^|/)zram0[[:space:]]' /proc/swaps; then
            CURRENT=${'(cat "$Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}(cat "${'Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/disksize" 2>/dev/null || echo 0)
            echo "SKIP: zram0 already active (${'{CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=$(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}{CURRENT} bytes); left untouched"
            exit 0
        fi

        command -v mkswap >/dev/null 2>&1 || { echo "SKIP: mkswap unavailable"; exit 0; }
        command -v swapon >/dev/null 2>&1 || { echo "SKIP: swapon unavailable"; exit 0; }
        AVAIL=${'(awk '/^MemAvailable:/ {print $2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}(awk '/^MemAvailable:/ {print ${'2}' /proc/meminfo)
        AVAIL=${AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}2}' /proc/meminfo)
        AVAIL=${'{AVAIL:-0}
        if [ "$AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}{AVAIL:-0}
        if [ "${'AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=$(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}AVAIL" -lt 262144 ]; then
            echo "SKIP: less than 256 MiB available RAM; no changes made"
            exit 0
        fi

        CURRENT=${'(cat "$Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}(cat "${'Z/disksize" 2>/dev/null || echo 0)
        if [ "$CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/disksize" 2>/dev/null || echo 0)
        if [ "${'CURRENT" -ne 0 ]; then
            echo 1 > "$Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}CURRENT" -ne 0 ]; then
            echo 1 > "${'Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=$(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/reset" || { echo "SKIP: cannot reset inactive zram"; exit 0; }
        fi

        ALGS=${'(cat "$Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}(cat "${'Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " $ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/comp_algorithm" 2>/dev/null | tr -d "[]" || echo "")
        SELECTED=""
        case " ${'ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "$SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}ALGS " in
            *" lz4 "*) SELECTED=lz4 ;;
            *" lzo-rle "*) SELECTED=lzo-rle ;;
            *" lzo "*) SELECTED=lzo ;;
        esac
        if [ -z "${'SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "$SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}SELECTED" ]; then
            echo "SKIP: no supported low-overhead compression algorithm; zram remains inactive"
            exit 0
        fi
        echo "${'SELECTED" > "$Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}SELECTED" > "${'Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "$Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/comp_algorithm" || { echo "SKIP: cannot select compression algorithm"; exit 0; }
        echo 524288000 > "${'Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "$DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}Z/disksize" || { echo "SKIP: cannot set 500 MiB size"; exit 0; }
        mkswap "${'DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "$DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}DEV" >/dev/null 2>&1 || { echo "SKIP: mkswap failed; zram remains inactive"; exit 0; }
        swapon -p 100 "${'DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=$SELECTED; priority=100"
    """.trimIndent()}DEV" || { echo "SKIP: swapon failed; zram remains inactive"; exit 0; }
        echo "OK: 500 MiB ZRAM enabled; algorithm=${'SELECTED; priority=100"
    """.trimIndent()}SELECTED; priority=100"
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
            Log.i(TAG, result ?: "ZRAM setup not run (root unavailable or timeout)")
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
