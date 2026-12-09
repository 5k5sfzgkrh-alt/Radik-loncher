# Radik 0.5.0 — unified Metro interface

## Goal
Apply the approved Lumia/Windows Phone Metro visual language from the Radik TV concept presentation consistently to the existing launcher screens without replacing their behavior.

## Base and isolation
- Base: `radik-0.4.1-remote-fixes`.
- Development branch: `radik-0.5-metro-full-ui`.
- Stable branches and releases remain untouched.
- Package identity remains `com.radik.launcher.tv`.
- Version: `Radik 0.5.0`, versionCode 34.
- No changes to TV firmware, Android system partitions, boot, recovery, vbmeta, DTB/DTBO or vendor files.

## Visual rules
- Black canvas, flat saturated Lumia tiles, dark neutral surfaces.
- Square corners; no heavy gradients, blur, shadows or continuous animations.
- High-contrast white focus outline for D-pad/OK navigation.
- Reuse the same palette in the on-device launcher, file manager, optimization, terminal, pairing screen and Safari Remote.
- Preserve readable text and touch-friendly controls in Safari.

## Feature preservation
- Main launcher tabs, app discovery, launch/hide/favorites and D-pad navigation.
- Clock, date, weather and city selection.
- Safari Remote pairing, touchpad, screen mirror, buttons, text input and media control.
- Safari file manager operations, APK transfer/install flow and terminal bridge.
- On-device read-only file browser and partition inventory.
- System/process/HAL diagnostics and existing safety guards.
- Radik keyboard and assistant integration.
- Existing AirPlay receiver remains installed and enabled.

## Performance budget
- No new UI framework, image-heavy backgrounds, custom font packs or animation libraries.
- No new runtime dependency for theming.
- Keep existing lazy app indexing, bounded file listings, chunked transfers and foreground remote service behavior.
- Keep WebRTC hardware-first behavior; do not introduce software video encoding.
- Avoid additional always-on services, periodic scans or background animations.

## Validation required
- CI: assistant-core unit tests, Android lint, release APK build, package/version/signature checks.
- Physical TV: install-over update, D-pad focus on every screen, app launch, file browsing, root visibility, terminal, weather, AirPlay receiver, remote QR pairing, iPhone Safari touchpad/text/file transfer.
- Measure cold start and idle/active RAM on the actual TV. Emulator success alone does not establish hardware compatibility.
- Do not promote the prerelease to stable until TV and Safari checks pass.
