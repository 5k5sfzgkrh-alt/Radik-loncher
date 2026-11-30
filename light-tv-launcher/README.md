# Radik Launcher 2.0

Android TV home launcher for the HiSilicon television project. This branch builds a standalone launcher APK; it does not replace the existing Radik 1.x package.

## Current APK identity

- Application ID: `com.radik.launcher.tv.standalone`
- Android namespace / Activity package: `com.lighttv.launcher`
- Version name: `Radik Launcher 2.0`
- Version code: `7`
- Minimum Android: API 26 (Android 8.0)
- Target Android: API 34 (Android 14)
- Compile SDK: API 35
- UI: landscape Android TV, D-pad navigation
- Required app permission: Internet (weather only)
- No native libraries are bundled by the launcher; its Kotlin/Java code is not restricted to a single CPU ABI.

The application ID is intentionally different from the previous `com.radik.launcher.tv` package. It can be installed alongside that older package. Do not uninstall the older launcher merely to install or test this APK.

## Build locally

Requirements: JDK 17 or newer, Android SDK platform 35, Build Tools 35.0.0, and Gradle 8.9.

From the repository root, build the app:

```bash
cd light-tv-launcher
gradle --no-daemon lintDebug assembleDebug
```

APK output (relative to the module directory):

```
app/build/outputs/apk/debug/app-debug.apk
```

Verify package metadata and signature from the module directory:

```bash
aapt dump badging app/build/outputs/apk/debug/app-debug.apk
apksigner verify --verbose app/build/outputs/apk/debug/app-debug.apk
sha256sum app/build/outputs/apk/debug/app-debug.apk
```

Debug builds are signed with the runner's/local Android debug key. A later debug build made on another machine may have a different signing certificate, so Android can reject an in-place update. Check the installed package signature before updating an existing installation; do not uninstall it as a workaround without first preserving its data and confirming the rollback path.

## Run the Android 14 TV emulator test

The repository workflow is `.github/workflows/radik-aosp-design-test.yml`; its test driver is `.github/scripts/radik-aosp-design-test.sh`.

The workflow:
1. Checks out the exact commit being tested.
2. Builds the APK from that commit.
3. Verifies the APK package identity and signature and records its SHA-256.
4. Starts an AOSP Android 14 (API 34) TV emulator on x86_64.
5. Installs the APK, launches the explicit MainActivity, waits for Android to report the first displayed window, and captures the launcher screens and diagnostics.

To create and start a local AOSP Android 14 TV emulator (Linux/macOS with Android SDK tools installed), run from the repository root:

```bash
sdkmanager "platform-tools" "emulator" "system-images;android-34;default;x86_64"
avdmanager create avd -n Radik_TV_API_34 -k "system-images;android-34;default;x86_64" -d tv_1080p
emulator -avd Radik_TV_API_34 -no-window -gpu swiftshader_indirect -noaudio -no-boot-anim &
```

Build the APK from `light-tv-launcher/` as described above. Then return to the repository root, wait until `adb shell getprop sys.boot_completed` returns `1`, and run:

```bash
cd "$(git rev-parse --show-toplevel)"
export GITHUB_WORKSPACE="$PWD"
bash .github/scripts/radik-aosp-design-test.sh light-tv-launcher/app/build/outputs/apk/debug/app-debug.apk
```

The script writes screenshots and diagnostic text files to `design-test-output/`.

### What the emulator test does and does not prove

- The emulator validates Android 14 UI startup, navigation, screen rendering, package identity, and basic crash/ANR behaviour.
- The emulator uses x86_64 AOSP, not the television's HiSilicon SoC. It does not validate TV-specific vendor services, panel output, Wi-Fi/Bluetooth drivers, HDMI/CEC, or hardware performance.
- AOSP emulator does not have the television's ROOT implementation. ROOT commands, Dolphin disable/restore, the file manager's privileged paths, and AirPlay receiver boot integration are not validated by this test.
- The test driver selects an `emulator-*` ADB serial only and refuses to run against a physical device. This prevents an accidental APK install on a connected TV.
- The emulator test is a UI smoke test, not a substitute for a cold-boot test on the actual TV.

## Current behaviour and safety

- App discovery runs in a background thread and searches both Android TV `LEANBACK_LAUNCHER` and standard `LAUNCHER` activities.
- Hiding an app changes only Radik's displayed tiles/list. It does not uninstall, disable, or modify that app.
- The file manager is read-only. It does not write, move, rename, or delete files.
- Dolphin operations are separate, explicitly user-confirmed ROOT actions. They target user 0 only; the system APK under `/system/priv-app` is not deleted. The restore action uses Android Package Manager.
- The AirPlay receiver is a separate application. Radik only checks for package `io.github.jqssun.airplay` and can request its boot preference through the receiver's SettingsReceiver. The receiver APK is not built, installed, or updated by this launcher workflow.
- No system, vendor, boot, recovery, DTBO, vbmeta, bootloader, panel calibration, Wi-Fi, or Bluetooth firmware partitions are modified by the launcher.

Before using ROOT actions on the television, confirm that Radik is the current HOME app, verify ROOT with the device-supported command `su 0 id`, and retain a working route back to the stock launcher. Never test Dolphin removal or AirPlay boot configuration in the generic AOSP emulator and infer that the operation is safe on the TV.

## Target device context

Previous live diagnostics for the target TV reported Android 14, HiSilicon Hi3751V553, `bigfish` board, ARMv7 CPU, approximately 1 GB RAM, and eMMC storage. These are device diagnostics, not values inferred by the AOSP emulator. The launcher itself does not hard-code a SoC or board check.
