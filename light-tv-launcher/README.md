# Радик — Android TV

## APK identity
- Package: `com.radik.launcher.tv`
- Namespace / Activity package: `com.lighttv.launcher`
- Version: `Radik 0.1.0` (versionCode 1)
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

GitHub Actions workflow `.github/workflows/light-tv-launcher.yml` builds the debug APK, verifies package identity/signature and publishes a release. The AOSP Android 14 TV smoke test is `.github/workflows/radik-aosp-design-test.yml`.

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

Debug APKs may be signed with a different key on each runner. Check signing compatibility before updating an installed build. Keep the existing launcher and a rollback route until the new APK is verified on the TV.


## Radik 0.3.9 fixes

This branch contains Android 14 pointer-injection fallback, acknowledged input events, reliable remote text input through the hidden Radiq keyboard, bounded Safari power requests, and queued weather refresh scheduling. ZRAM remains guarded: an already active zram0 swap device is never resized or disabled.


### Radik 0.3.10 — Safari file manager

Adds low-memory, chunked uploads from iPhone Safari, download, folder creation, rename, copy, move and reversible trash. File changes are restricted to `/storage/emulated/0`; system and vendor partitions remain read-only. Uploads are streamed in 48 KiB chunks and capped at 128 MiB.


### Radik 0.3.11 — weather refresh

Open-Meteo is the direct forecast source. Coordinates are cached per selected city; successful data refreshes every 30 minutes, failed requests retry after 5 minutes, and queued manual refreshes run after any active request. Previous weather values remain visible but are marked stale when a refresh fails.


## Radik 0.3.17 — faster Safari file uploads

The paired Safari file manager uploads files in 256 KiB chunks. On the TV, each upload uses one persistent ROOT-owned streaming writer instead of launching a new shell and decoding a Base64 shell pipeline for every 48 KiB chunk. Uploads remain limited to 128 MiB, are staged in a temporary file, and are moved into place only after the final byte count is verified. Actual speed still depends on Wi-Fi quality, router band, and TV storage performance.
