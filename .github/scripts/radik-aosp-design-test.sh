#!/usr/bin/env bash
set -euo pipefail

APK_RELATIVE_PATH="${1:?APK path argument is required}"
WORKSPACE="${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is not set}"
OUT="$WORKSPACE/design-test-output"
APK="$WORKSPACE/$APK_RELATIVE_PATH"
PACKAGE="com.radik.launcher.tv.standalone"
ACTIVITY="$PACKAGE/com.lighttv.launcher.MainActivity"

mkdir -p "$OUT"
test -s "$APK"

# Never let a local emulator test fall through to a connected physical TV.
# Use ANDROID_SERIAL only when it explicitly names an emulator; otherwise
# auto-select exactly one online emulator-* device.
DEVICE_SERIAL="${ANDROID_SERIAL:-}"
if [ -z "$DEVICE_SERIAL" ]; then
  mapfile -t ONLINE_EMULATORS < <(adb devices | awk 'NR > 1 && $2 == "device" && $1 ~ /^emulator-/ { print $1 }')
  if [ "${#ONLINE_EMULATORS[@]}" -ne 1 ]; then
    adb devices | tee "$OUT/adb-devices.txt"
    echo "Expected exactly one online Android emulator; no physical device will be used." | tee "$OUT/device-selection-error.txt"
    exit 1
  fi
  DEVICE_SERIAL="${ONLINE_EMULATORS[0]}"
fi
if [[ "$DEVICE_SERIAL" != emulator-* ]]; then
  echo "Refusing non-emulator ADB target: $DEVICE_SERIAL" | tee "$OUT/device-selection-error.txt"
  exit 1
fi
if ! adb devices | awk -v serial="$DEVICE_SERIAL" 'NR > 1 && $1 == serial && $2 == "device" { found = 1 } END { exit !found }'; then
  adb devices | tee "$OUT/adb-devices.txt"
  echo "Selected emulator is not online: $DEVICE_SERIAL" | tee "$OUT/device-selection-error.txt"
  exit 1
fi
echo "$DEVICE_SERIAL" | tee "$OUT/emulator-serial.txt"
adb_cmd() { adb -s "$DEVICE_SERIAL" "$@"; }

adb_cmd wait-for-device
# ADB can become available before Android has finished its first boot. Wait for
# Package Manager and system services to settle before installing or launching.
BOOTED=0
for attempt in $(seq 1 120); do
  if [ "$(adb_cmd shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
    BOOTED=1
    break
  fi
  sleep 2
done
if [ "$BOOTED" -ne 1 ]; then
  echo "Android did not finish booting within 240 seconds" | tee "$OUT/boot-timeout.txt"
  adb_cmd logcat -d -v time > "$OUT/logcat-boot-failure.txt"
  exit 1
fi

# Let post-boot dexopt, media scan and SystemUI startup settle.
sleep 15
adb_cmd shell getprop ro.build.version.release | tee "$OUT/android-version.txt"
adb_cmd shell getprop ro.build.fingerprint | tee "$OUT/build-fingerprint.txt"
cp "$APK" "$OUT/Radik-Launcher-2.0-tested.apk"
sha256sum "$APK" | tee "$OUT/tested-apk-sha256.txt"
adb_cmd install -r "$OUT/Radik-Launcher-2.0-tested.apk"
adb_cmd shell pm path "$PACKAGE" | tee "$OUT/installed-package.txt"
adb_cmd shell dumpsys package "$PACKAGE" > "$OUT/package-details.txt"
grep -Fq "$PACKAGE" "$OUT/installed-package.txt"

# Force a genuine cold process start after installation, then ignore boot-time
# log noise so startup/crash checks refer to this launch.
adb_cmd shell am force-stop "$PACKAGE"
adb_cmd logcat -c
adb_cmd shell am start -W -n "$ACTIVITY" | tee "$OUT/launch-timing.txt"

dump_ui() {
  adb_cmd shell uiautomator dump /sdcard/radik-window.xml >/dev/null 2>&1
  adb_cmd pull /sdcard/radik-window.xml "$OUT/current-window.xml" >/dev/null
}

wait_for_text() {
  local expected="$1"
  local description="$2"
  for attempt in $(seq 1 30); do
    if dump_ui && grep -Fq "$expected" "$OUT/current-window.xml"; then
      return 0
    fi
    sleep 1
  done
  echo "Expected UI text not found: $description ($expected)" | tee -a "$OUT/ui-test-failures.txt"
  cp "$OUT/current-window.xml" "$OUT/ui-failure-window.xml" 2>/dev/null || true
  adb_cmd shell dumpsys activity activities > "$OUT/ui-failure-activities.txt" 2>&1 || true
  adb_cmd shell dumpsys window windows > "$OUT/ui-failure-windows.txt" 2>&1 || true
  adb_cmd logcat -d -v time | grep -E "RadikStartup|AndroidRuntime|FATAL EXCEPTION|ANR in|com\.radik\.launcher\.tv\.standalone" | tail -n 300 > "$OUT/ui-failure-logcat.txt" || true
  echo "--- Captured UI hierarchy at failure ---"
  cat "$OUT/ui-failure-window.xml" 2>/dev/null || true
  echo "--- Recent launcher and activity logs ---"
  cat "$OUT/ui-failure-logcat.txt" 2>/dev/null || true
  return 1
}

capture_screen() {
  local filename="$1"
  local expected="$2"
  local description="$3"
  wait_for_text "$expected" "$description"
  adb_cmd exec-out screencap -p > "$OUT/$filename.png"
  test -s "$OUT/$filename.png"
  cp "$OUT/current-window.xml" "$OUT/$filename.xml"
}

DISPLAYED=0
for attempt in $(seq 1 90); do
  if adb_cmd logcat -d -v brief -s ActivityTaskManager:I | grep -Fq "Displayed $ACTIVITY"; then
    DISPLAYED=1
    break
  fi
  sleep 1
done
if [ "$DISPLAYED" -ne 1 ]; then
  echo "Radik did not report a displayed first window within 90 seconds" | tee "$OUT/launch-timeout.txt"
  adb_cmd logcat -d -v time > "$OUT/logcat-launch-failure.txt"
  exit 1
fi

capture_screen "01-home" "ХОРОШЕГО ВЕЧЕРА" "home screen"

# The app must report its first frame; record it separately for comparison
# between commits. A very high value is a startup regression, not just a
# successful ActivityTaskManager launch.
adb_cmd logcat -d -v brief -s RadikStartup:I > "$OUT/startup-metrics.txt"
FIRST_FRAME_MS="$(grep -oE 'first-frame \+[0-9]+ms' "$OUT/startup-metrics.txt" | tail -n 1 | grep -oE '[0-9]+' || true)"
if [ -z "$FIRST_FRAME_MS" ]; then
  echo "RadikStartup first-frame metric was not emitted" | tee "$OUT/startup-metric-failure.txt"
  exit 1
fi
echo "$FIRST_FRAME_MS" | tee "$OUT/first-frame-ms.txt"
if [ "$FIRST_FRAME_MS" -gt 20000 ]; then
  echo "First frame exceeded 20 seconds: ${FIRST_FRAME_MS}ms" | tee "$OUT/startup-regression.txt"
  exit 1
fi

# Home -> Apps
adb_cmd shell input keyevent KEYCODE_DPAD_RIGHT
adb_cmd shell input keyevent KEYCODE_DPAD_CENTER
capture_screen "02-apps-tiles" "ПРИЛОЖЕНИЯ" "applications screen"

# Apps -> Settings
adb_cmd shell input keyevent KEYCODE_DPAD_RIGHT
adb_cmd shell input keyevent KEYCODE_DPAD_CENTER
capture_screen "03-settings-top" "НАСТРОЙКИ" "settings screen"
adb_cmd shell input swipe 960 850 960 300 500
sleep 2
capture_screen "04-settings-middle" "Сеть и Wi-Fi" "Android settings section"
adb_cmd shell input swipe 960 850 960 300 500
sleep 2
capture_screen "05-settings-lower" "AirPlay с iPhone" "AirPlay settings section"

# Settings -> Weather
adb_cmd shell input keyevent KEYCODE_DPAD_RIGHT
adb_cmd shell input keyevent KEYCODE_DPAD_CENTER
capture_screen "06-weather" "ПОДРОБНО О ПОГОДЕ" "weather screen"

# Weather -> About
adb_cmd shell input keyevent KEYCODE_DPAD_RIGHT
adb_cmd shell input keyevent KEYCODE_DPAD_CENTER
capture_screen "07-about" "ВАШ ТЕЛЕВИЗОР" "about screen"

# Save runtime diagnostics and fail if this app crashed or entered ANR during
# the interaction sequence. Emulator/system ANRs from unrelated packages are
# not treated as Radik failures.
adb_cmd logcat -d -v time > "$OUT/logcat.txt"
adb_cmd shell dumpsys activity activities > "$OUT/activities.txt"
adb_cmd shell dumpsys window windows > "$OUT/windows.txt"
adb_cmd shell dumpsys gfxinfo "$PACKAGE" > "$OUT/gfxinfo.txt"
if grep -Fq "ANR in $PACKAGE" "$OUT/logcat.txt"; then
  echo "Radik entered an ANR during the UI test" | tee "$OUT/anr-detected.txt"
  exit 1
fi
if awk '/FATAL EXCEPTION/{remaining=16} remaining>0{print;remaining--}' "$OUT/logcat.txt" | grep -Fq "$PACKAGE"; then
  echo "Radik threw a fatal exception during the UI test" | tee "$OUT/crash-detected.txt"
  exit 1
fi

echo "PASS: Android 14 TV launch, first-frame metric, five main screens, settings navigation, and no Radik crash/ANR." | tee "$OUT/RESULT.txt"
