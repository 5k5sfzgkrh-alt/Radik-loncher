# Радик — Android TV

## APK identity
- Package: `com.radik.launcher.tv`
- Namespace / Activity package: `com.lighttv.launcher`
- Version: `Radik 0.3.9` (versionCode 16)
- Minimum Android: API 26
- Target Android: API 34
- Compile SDK: API 35
- Target hardware: HiSilicon Hi3751V553, Android 14, ARM TV platform

## Build
Requirements: JDK 17+, Android SDK platform 35, Build Tools 35.0.0, Gradle 8.9.

```bash
cd light-tv-launcher
gradle --no-daemon lintDebug assembleDebug
```

APK: `app/build/outputs/apk/debug/app-debug.apk`.

GitHub Actions workflow `.github/workflows/light-tv-launcher.yml` builds the debug APK, verifies package identity/signature and publishes a release. The AOSP Android 14 TV smoke test is `.github/workflows/radik-aosp-design-test.yml`. Release signing is verified against the existing Radik certificate fingerprint by `.github/workflows/radik-0.3.7-release.yml`.

## Feature baseline
The starting application code was ported from the private Radiq Launcher project:
- Metro home/app screens and TV D-pad navigation;
- remote server for iPhone, touchpad, screen pointer/tap and key controls;
- APK transfer and integrity checking;
- app discovery, settings shortcuts, weather and device information;
- existing AirPlay receiver discovery without replacing the receiver.

The file browser is a read-only, low-memory rewrite and exposes ordinary storage plus ROOT-readable system directories and block-device name paths. The original Wishi Files GPL-3.0 source snapshot is retained in `third_party/WishiFiles/` for the integrated browser adaptation.

## Safety and test scope
The browser does not write, delete, rename, remount or flash partitions. The launcher does not modify boot, recovery, vbmeta, DTB/DTBO or vendor firmware. Existing AirPlay package `io.github.jqssun.airplay` must remain installed during receiver evaluation.

AOSP emulator checks validate Android UI/build behaviour only. They do not prove compatibility or performance on the physical HiSilicon TV. Root operations, pointer injection, AirPlay playback, Wi-Fi stability and memory use require a separate test on the television.

PR validation APKs are isolated debug builds (`.assisdev`) and must not replace the installed launcher. Release APKs use the persistent Radik signing key and verify its pinned SHA-256 certificate fingerprint before publication. Keep the previous APK and a rollback route until the new build is verified on the TV.
