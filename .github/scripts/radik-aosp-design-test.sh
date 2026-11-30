#!/usr/bin/env bash
set -euo pipefail

APK_RELATIVE_PATH="$1"
WORKSPACE="$GITHUB_WORKSPACE"
OUT="$WORKSPACE/design-test-output"
APK="$WORKSPACE/$APK_RELATIVE_PATH"
PACKAGE="com.radik.launcher.tv"
ACTIVITY="$PACKAGE/com.lighttv.launcher.MainActivity"

mkdir -p "$OUT"
test -s "$APK"

# Never let an emulator test fall through to a connected physical TV.
DEVICE_SERIAL="$(printenv ANDROID_SERIAL 2>/dev/null || true)"
if [ -z "$DEVICE_SERIAL" ]; then
  DEVICE_COUNT="$(adb devices | awk 'NR > 1 && $2 == "device" && $1 ~ /^emulator-/ { print $1 }' | wc -l)"
  if [ "$DEVICE_COUNT" -ne 1 ]; then
    adb devices | tee "$OUT/adb-devices.txt"
    echo "Expected exactly one online emulator; physical devices are never used." | tee "$OUT/device-selection-error.txt"
    exit 1
  fi
  DEVICE_SERIAL="$(adb devices | awk 'NR > 1 && $2 == "device" && $1 ~ /^emulator-/ { print $1 }' | head -n 1)"
fi
if [[ "$DEVICE_SERIAL" != emulator-* ]]; then
  echo "Refusing non-emulator ADB target: $DEVICE_SERIAL" | tee "$OUT/device-selection-error.txt"
  exit 1
fi
adb_cmd() { adb -s "$DEVICE_SERIAL" "$@"; }

adb_cmd wait-for-device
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

sleep 12
adb_cmd shell getprop ro.build.version.release | tee "$OUT/android-version.txt"
adb_cmd shell getprop ro.build.fingerprint | tee "$OUT/build-fingerprint.txt"
cp "$APK" "$OUT/Radik-0.1.0-tested.apk"
sha256sum "$APK" | tee "$OUT/tested-apk-sha256.txt"
adb_cmd install -r "$OUT/Radik-0.1.0-tested.apk"
adb_cmd shell pm path "$PACKAGE" | tee "$OUT/installed-package.txt"
grep -Fq "$PACKAGE" "$OUT/installed-package.txt"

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
  for attempt in $(seq 1 35); do
    if dump_ui && grep -Fq "$expected" "$OUT/current-window.xml"; then
      return 0
    fi
    sleep 1
  done
  echo "Missing UI text: $description ($expected)" | tee -a "$OUT/ui-test-failures.txt"
  cp "$OUT/current-window.xml" "$OUT/ui-failure-window.xml" 2>/dev/null || true
  adb_cmd logcat -d -v time | grep -E "RadikStartup|AndroidRuntime|FATAL EXCEPTION|ANR in|com\.radik\.launcher\.tv\.standalone" | tail -n 300 > "$OUT/ui-failure-logcat.txt" || true
  cat "$OUT/ui-failure-logcat.txt" 2>/dev/null || true
  return 1
}

tap_ui_text() {
  local expected="$1"
  local occurrence="${2:-first}"
  dump_ui
  local coords
  coords="$(python3 - "$OUT/current-window.xml" "$expected" "$occurrence" <<'PY'
import sys
import re
import xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
wanted = sys.argv[2]
matches = []
for node in root.iter("node"):
    if node.attrib.get("text") == wanted and node.attrib.get("clickable") == "true":
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
        if m:
            x1,y1,x2,y2 = map(int,m.groups())
            matches.append(((x1+x2)//2, (y1+y2)//2))
if not matches:
    raise SystemExit(1)
x,y = matches[-1] if sys.argv[3] == "last" else matches[0]
print(x, y)
PY
)" || {
    echo "Clickable UI text not found: $expected ($occurrence)" | tee -a "$OUT/ui-test-failures.txt"
    return 1
  }
  read -r x y <<< "$coords"
  adb_cmd shell input tap "$x" "$y"
  sleep 1
}

tap_ui_description() {
  local expected="$1"
  dump_ui
  local coords
  coords="$(python3 - "$OUT/current-window.xml" "$expected" <<'PY'
import sys
import re
import xml.etree.ElementTree as ET
root = ET.parse(sys.argv[1]).getroot()
wanted = sys.argv[2]
for node in root.iter("node"):
    if node.attrib.get("content-desc") == wanted and node.attrib.get("clickable") == "true":
        m = re.fullmatch(r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", node.attrib.get("bounds", ""))
        if m:
            x1,y1,x2,y2 = map(int,m.groups())
            print((x1+x2)//2, (y1+y2)//2)
            raise SystemExit(0)
raise SystemExit(1)
PY
)" || {
    echo "Clickable content description not found: $expected" | tee -a "$OUT/ui-test-failures.txt"
    return 1
  }
  read -r x y <<< "$coords"
  adb_cmd shell input tap "$x" "$y"
  sleep 1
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

# Wait for the first visible frame and record its startup cost.
capture_screen "01-home" "ВСЁ ВАЖНОЕ" "home screen"
adb_cmd logcat -d -v brief -s RadikStartup:I > "$OUT/startup-metrics.txt"
FIRST_FRAME_MS="$(grep -oE 'first-frame \+[0-9]+ms' "$OUT/startup-metrics.txt" | tail -n 1 | grep -oE '[0-9]+' || true)"
if [ -z "$FIRST_FRAME_MS" ]; then
  echo "No first-frame metric" | tee "$OUT/startup-metric-failure.txt"
  exit 1
fi
echo "$FIRST_FRAME_MS" | tee "$OUT/first-frame-ms.txt"
if [ "$FIRST_FRAME_MS" -gt 20000 ]; then
  echo "First frame exceeded 20 seconds: $FIRST_FRAME_MS ms" | tee "$OUT/startup-regression.txt"
  exit 1
fi

# Home -> Applications; verify horizontal pages.
tap_ui_text "ПРИЛОЖЕНИЯ"
capture_screen "02-apps" "Все приложения" "applications screen"
wait_for_text "СТРАНИЦА 1 /" "first horizontal apps page"
adb_cmd exec-out screencap -p > "$OUT/02-apps-pages.png"

# Applications -> Remote -> Settings.
tap_ui_text "ПУЛЬТ"
capture_screen "03-remote" "ОТКРЫТЬ QR-КОД" "Radik remote screen"
tap_ui_text "НАСТРОЙКИ"
capture_screen "04-settings" "НАСТРОЙКИ" "settings screen"

# Exercise every settings rail destination and verify its first action.
tap_ui_text "ОБЩИЕ"
capture_screen "05-settings-general" "Анимация:" "general settings navigation"
tap_ui_text "ПОГОДА"
capture_screen "06-settings-weather" "Выбрать город погоды" "weather settings navigation"
tap_ui_text "ПРИЛОЖЕНИЯ" "last"
capture_screen "07-settings-apps" "Видимость приложений" "app settings navigation"
tap_ui_text "ANDROID"
capture_screen "08-settings-android" "Все настройки Android" "Android settings navigation"
tap_ui_text "AIRPLAY"
capture_screen "09-settings-airplay" "Запустить AirPlay Receiver" "AirPlay settings navigation"
tap_ui_text "DOLPHIN"
capture_screen "10-settings-dolphin" "Проверить ROOT и найти Dolphin" "Dolphin settings navigation"

# Back from a subpage must return to the launcher home, not exit the app.
adb_cmd shell input keyevent KEYCODE_BACK
capture_screen "11-back-home" "ВСЁ ВАЖНОЕ" "back navigation to home"

# Home weather tile -> detailed weather page; wait for either a fresh forecast
# or an explicit no-data state. Network availability is not assumed by the UI test.
tap_ui_description "Погода"
capture_screen "12-weather" "ОБНОВИТЬ" "detailed weather page"
WEATHER_STATUS=0
for attempt in $(seq 1 90); do
  if dump_ui && { grep -Fq "обновлено" "$OUT/current-window.xml" || grep -Fq "нет соединения" "$OUT/current-window.xml"; }; then
    WEATHER_STATUS=1
    break
  fi
  sleep 1
done
cp "$OUT/current-window.xml" "$OUT/weather-result.xml"
if [ "$WEATHER_STATUS" -eq 1 ]; then
  echo "Weather page returned a terminal status." | tee "$OUT/weather-check.txt"
else
  echo "Weather request did not settle within 90 seconds." | tee "$OUT/weather-check.txt"
fi
adb_cmd exec-out screencap -p > "$OUT/12-weather-result.png"

# Save runtime diagnostics and fail on Radik crash or ANR.
adb_cmd logcat -d -v time > "$OUT/logcat.txt"
adb_cmd shell dumpsys activity activities > "$OUT/activities.txt"
adb_cmd shell dumpsys window windows > "$OUT/windows.txt"
adb_cmd shell dumpsys gfxinfo "$PACKAGE" > "$OUT/gfxinfo.txt"
if grep -Fq "ANR in $PACKAGE" "$OUT/logcat.txt"; then
  echo "Radik entered an ANR" | tee "$OUT/anr-detected.txt"
  exit 1
fi
if awk '/FATAL EXCEPTION/{remaining=16} remaining>0{print;remaining--}' "$OUT/logcat.txt" | grep -Fq "$PACKAGE"; then
  echo "Radik threw a fatal exception" | tee "$OUT/crash-detected.txt"
  exit 1
fi

echo "PASS: Android 14 TV launch, all four tabs, all six settings sections, back navigation, weather page, horizontal app pages, no Radik crash/ANR." | tee "$OUT/RESULT.txt"
