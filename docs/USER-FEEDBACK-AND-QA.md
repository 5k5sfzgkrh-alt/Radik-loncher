# User feedback and QA notes — Radik

Updated: 2026-12-01
Branch reviewed: `radik-remote-hardening`
Scope: record user-reported TV behavior and code-review findings. No APK, TV settings, partitions, or user data were changed.

## User-reported issues (must be reproduced on the target TV)

1. **Weather does not refresh**
   - Manual refresh button has no visible effect.
   - Automatic refresh every 30 minutes also appears not to run.
   - Treat this as a confirmed user-visible defect; root cause is not yet established.
2. **iPhone → TV text entry is intermittent**
   - Delivery sometimes works and sometimes does not; trigger/conditions are unknown.
   - Text already sent to the TV cannot be erased from the iPhone remote.
   - Required behavior: either provide a usable on-TV keyboard, or preferably make the iPhone remote field and TV text-editing field behave as one synchronized editor: insertions, cursor movement, Backspace/Delete, select/clear, and visible current text must stay in sync.
3. **Menu and focus navigation**
   - Audit the order and logic of all menus and selectable controls.
   - Verify D-pad focus movement, visible focus, opening/closing selection windows/dialogs, returning focus to the invoking control, and switching between sections.
   - Do not assume navigation works merely because controls have click listeners.
4. **File manager**
   - User asks to verify that a file manager exists in source and is reachable.

## Code review findings (source inspection only; not physical-TV verification)

### Weather — `MainActivity.kt`
- A 30-minute `weatherTick` runnable calls `loadWeather()` (around lines 88–92).
- It is scheduled on `onResume()` and cancelled in `onPause()` (around lines 151–162 and 236–241). Time spent while Activity is paused is not caught up.
- Initial load is scheduled after 1.5 seconds; weather screen rendering also calls `loadWeather()`.
- Manual refresh calls `loadWeather(force = true)` after clearing `weather_updated` (around lines 626–628).
- `loadWeather()` starts a background Thread, first calls Open-Meteo geocoding, then ProjectEOL MCP, with Open-Meteo forecast fallback. It sets `weatherBusy`; a request while busy returns early.
- HTTP calls have 10s connect / 20s read timeouts in the ProjectEOL helper. Failures are largely swallowed by the fallback path; the UI may not explain the underlying error clearly.
- Next work: add explicit request IDs / generation checks, a visible loading + last-attempt + source + error state, reliable retry/backoff, and lifecycle-safe scheduling. Confirm network permission, DNS/TLS/timeouts, geocoding result, ProjectEOL MCP response parsing and fallback response on the actual TV. Ensure manual refresh always bypasses cache and cannot be silently ignored by a stale in-flight request.

### iPhone text entry — `RadikControlService.kt`, `RadiqKeyboardService.kt`
- Safari page currently has a single text input (`#remote-text`) and an “Отправить” button. Text is sent only on button/Enter; successful send clears the iPhone input. There is no remote Backspace/Delete/clear operation and no live synchronization.
- Server `executeText()` first tries `RadiqKeyboardService.submitRemoteText()`, then falls back to ADB InputServer and finally root `input text`.
- `RadiqKeyboardService.submitRemoteText()` requires an active IME service and current InputConnection; it returns false if service/connection is unavailable and has a 2-second wait. This is a plausible cause of intermittent delivery, but must be confirmed with logs.
- The ADB fallback is not equivalent to editing an existing field: shell `input text` inserts text as a command, and Unicode/Cyrillic behavior can differ. The helper also polls its response queue for only 40ms; verify acknowledgements and command/result correlation.
- Implement a single editing-session protocol, not independent append-only sends: start session against focused TV editor; maintain a session/buffer and cursor; send insert, backspace, delete, clear, cursor/selection and commit actions; acknowledge every operation; report explicit failure to Safari; prevent duplicate sends on retry. Preferred UI: type on iPhone while TV shows the same evolving text; include Backspace and Clear on the iPhone remote. If the target app cannot expose an InputConnection, offer a dedicated on-TV text-entry dialog/keyboard as a clearly separate fallback. Do not claim live mirroring until tested.

### Menu / D-pad focus — `MainActivity.kt` and dialogs
- The main screen advertises LEFT/RIGHT for sections and UP/DOWN for tiles, but the inspected main activity does not show an explicit global D-pad navigation controller.
- Settings section rail items are focusable `TextView`s with click listeners. Clicking scrolls the body to a section and requests focus on the section view. There are no explicit `nextFocusUp/Down/Left/Right` links in this rail code.
- Native Android focus search may work for some layouts, but geometry-based focus is not proof of correct, predictable TV navigation. Check that focus does not jump behind dialogs, become lost in ScrollViews, or skip controls.
- Add an explicit focus map / directional navigation where native geometry is ambiguous. Every dialog must have an initial focused action, predictable D-pad order, visible focus state, Back/Escape close behavior, and focus restoration to the control that opened it.
- Test every tab, settings rail, settings body, app tiles/list, weather city chooser, package/process dialogs, terminal, file manager, remote pairing and all confirmation dialogs with a physical D-pad and OK/Back.

### File manager — confirmed in source
- `FileManagerActivity.kt` exists. It is registered in `AndroidManifest.xml` as an exported Activity with MAIN + LAUNCHER + LEANBACK_LAUNCHER and its own `ic_file_manager` icon.
- It provides root-backed read-only browsing, quick paths (/storage, /system, /vendor, /data, /product, /odm), file preview up to 16 KB, and partition/mount listing.
- It explicitly does NOT provide write, delete, rename, remount, or partition modification commands. Keep this read-only safety boundary unless separately specified and reviewed.
- There is also a separate Safari web file browser in `RadikControlService.kt` with directory listing and download controls; do not confuse it with the Android TV FileManagerActivity.
- Source presence and manifest registration are confirmed; physical visibility in the TV launcher/app drawer has not yet been tested.

## Required QA sequence before calling these features fixed
1. Weather: fresh launch, wait 2 minutes, manual refresh, change city, wait 30+ minutes with launcher foreground, leave/return from another app, Wi-Fi loss/recovery. Record timestamps, selected city, source, error and whether displayed values change.
2. Text: test Cyrillic, Latin, spaces, punctuation, emoji, long text, repeated sends, app switching, losing/regaining editor focus, IME enabled/disabled, Backspace, Delete, Clear, cursor movement, and reconnection. Verify the TV field after every operation.
3. Navigation: traverse every screen using only D-pad/OK/Back; record every dead-end, skipped control, unexpected jump, invisible focus, modal that cannot close, and focus not restored after closing.
4. File manager: confirm icon and launch entry on TV; browse user storage and read-only system/vendor paths; inspect text preview and partition listing; confirm no destructive actions are exposed.

## Safety / release constraints
- Do not flash firmware or alter system/vendor/boot/recovery/vbmeta/DTB/DTBO/partitions as part of this QA.
- Do not delete files or disable packages as part of reproducing these issues.
- Treat all findings as source-code observations until physically tested on the user's TV.
