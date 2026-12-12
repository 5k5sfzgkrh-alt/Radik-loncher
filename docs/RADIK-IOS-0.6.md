# Radik iOS 0.6.3 — parallel-install development build

## Branch and identity
- Branch: `radik-ios-style-side-by-side`
- Base: `radik-0.5-metro-full-ui`
- Display name: Radik iOS
- Package: `com.radik.ios.tv` (distinct from stable `com.radik.launcher.tv`)
- Version: `0.6.3`, versionCode `38`
- English product name; existing feature labels and assistant conversations remain in Russian until separately localized.

## Design
- iOS 18 / tvOS-inspired hierarchy: opaque surfaces, rounded cards, simple system typography, blue selection/focus.
- Automatic light/dark palette follows Android's current UI mode.
- No glass, transparency, blur, Compose, new runtime libraries, or continuous decorative animation.
- Hybrid home: four primary actions, compact quick actions, weather, favorites.
- D-pad focus remains visible and actions remain accessible through OK/Back.
- Safari Remote CSS uses opaque iOS-like surfaces and blue focus; honors iPhone light/dark preference.

## Existing functionality that must remain
| Feature | Existing implementation retained |
|---|---|
| ROOT file browser and partition visibility | `FileManagerActivity.kt` |
| APK transfer/install | `ApkTransferManager.kt`, `RadikWebFileManager.kt` and existing install intents |
| On-device terminal / ROOT shell | `TerminalActivity.kt`, `RadikTerminalBridge.kt` |
| Safari Remote, touchpad, TV keys, screen mirroring | `RadikControlService.kt`, `RadikScreenCapturer.kt`, `RadikWebRtcStreamer.kt`, pairing activity |
| AirPlay receiver integration | Existing receiver discovery/launch/autostart code; external receiver package is not bundled or replaced |
| Radik keyboard | `RadiqKeyboardService.kt` and input-method manifest registration |
| Weather and city preference | Existing Open-Meteo implementation and cached preferences |
| Favorites and hidden-app management | Existing package index and SharedPreferences logic |
| Process/package management and diagnostics | `OptimizationActivity.kt` |
| Asya assistant | Existing `AssistantWebUi.kt` served by Safari Remote; confirmation flow retained |

## Parallel installation and remote service isolation
- The distinct application ID allows Android to install Radik iOS next to the stable Radik without uninstalling it or overwriting its app data.
- The iOS variant uses TCP port 8767 for its Safari Remote; the stable launcher retains 8765 and the isolated assistant test package retains 8766.
- Its boot receiver is disabled to avoid two installed launchers both starting persistent remote services on every boot. Launching Radik iOS starts its own service from MainActivity.
- Both apps may remain installed. Do not keep both launchers actively running as HOME simultaneously; test one at a time to avoid unnecessary RAM/CPU use on the 1 GB TV.

## Performance and safety constraints
- Keep the existing Android View implementation and current dependencies.
- Do not alter system/vendor partitions, disable system packages, or modify AirPlay receiver binaries.
- ROOT browsing remains governed by existing safeguards; destructive actions require explicit confirmation.
- Do not promote to stable until CI passes and physical-TV checks cover D-pad navigation, ROOT, APK install, terminal, remote QR, iPhone Safari, AirPlay, keyboard, weather, favorites, and Asya.

## Validation status
This branch is a development build. CI and physical-TV validation are required. A successful APK build does not prove that every function works on the HiSilicon television.


## 0.6.2 changes
- Safari Remote command sequence persistence uses asynchronous SharedPreferences apply instead of blocking commit on every key event.
- The command endpoint returns server-side processing time; Safari records round-trip latency for diagnostics.
- Small HTTP responses enable TCP_NODELAY to reduce avoidable acknowledgement delay.
- Removed the persistent top navigation row; core sections remain reachable from the home screen, and Terminal has a direct home shortcut.
- No new runtime libraries, services, or polling loops were added.

- Safari Remote Files now uses a light/dark Apple Files-inspired layout and an «Открыть на ТВ» action. Compatible media and documents are streamed read-only through a root-backed content provider; APKs go to the Android system installer.


## 0.6.2 screen mirroring startup
- On Radik iOS cold launch, the launcher opens the existing pairing Activity and requests Android's system MediaProjection consent if no grant is active in the process.
- After consent, the Activity returns to the launcher; Safari Remote starts its WebRTC receiver automatically when the page opens.
- Android 14 still requires the user to confirm the system screen-capture prompt. The app does not bypass or automate that security confirmation.
- Declining consent leaves ordinary remote buttons available; the prompt is not looped within the same launch.


## 0.6.3 reliability fixes
- MediaProjection auto-consent is attempted only once per installation state. Denial or service initialization failure does not trigger an automatic consent loop on the next launcher recreation.
- A manual retry remains available from the Remote pairing screen and always uses a new Android system consent flow.
- Duplicate projection-grant service intents are ignored while a valid grant is active.
- The WebRTC capturer marks the one-time consent token as consumed before calling `getMediaProjection()`; a failed first acquisition is not retried with the same token.
- If capture startup fails after permission was accepted, the grant is invalidated and the UI is informed that a fresh manual consent is required.
- The clock refreshes on Android time, date, and timezone change broadcasts in addition to the existing minute tick and Activity resume.
- Android system time/timezone are displayed as supplied by the device; the app does not silently change system clock settings.

## 0.6.3 validation
- CI runs assistant-core unit tests, Android lint, release APK build, package/version checks, and signing-certificate verification.
- Physical-TV verification remains required for MediaProjection consent, repeated Safari connection attempts, manual retry after denial, and clock behavior after time/timezone changes.


## Radik iOS 0.6.4 — compact Safari remote

- Restores a compact text-entry row directly on the Remote page. The iPhone field streams composing text through the Radiq keyboard service to the currently focused TV editor; the separate Terminal tab and its command-input field remain independent.
- Keeps Terminal as a separate page/tab with its own output, copy actions, and terminal input bridge.
- Fixes zoomed-screen taps by mapping the initial tap to TV display coordinates before a one-finger pan gesture begins. This prevents a tap at a new position from reusing the previous pointer coordinates.
- Reorganizes the remote controls into a compact D-pad, Back/Home/Menu, volume, mute and media controls.
- Opens the native TV file manager at `/storage/emulated/0` by default.
- Version code 39; version name Radik iOS 0.6.4. The build remains signed with the existing release key and keeps the package ID `com.radik.ios.tv`.
- CI success does not replace physical-TV validation, especially for the live text input method and zoomed pointer accuracy.


## Radik iOS 0.6.5 — automatic mirroring, touch mapping and dark Files UI

- Version code 40; version name Radik iOS 0.6.5. Package remains `com.radik.ios.tv`.
- On each cold launcher session, if no live MediaProjection grant exists, the launcher opens the pairing Activity and requests the Android system capture permission automatically. A denied request ends that Activity; the next cold launch may request again. Android 14's system "Start now" consent is still mandatory and is never bypassed.
- Safari Remote waits for the TV service's `screenCaptureReady` state and starts WebRTC automatically as soon as the system grant is active. Reconnect attempts use bounded backoff and resume when the service reports capture readiness; no extra Safari "Start" action is required.
- Display geometry prefers Android's override resolution when present, then physical resolution. Safari touch mapping waits for confirmed TV dimensions, reverses image fit/zoom/pan including frame borders, and maps source-video pixels to the actual display coordinate space before injecting pointer events.
- Safari Files uses a fixed dark Apple Files-inspired appearance, simple list rows, blue selection controls, and a file details/action sheet. Existing category filters, search, sort, multi-select, create-folder, upload from iPhone, download to iPhone, open-on-TV, APK installer handoff, copy, move, rename and permanent delete endpoints remain in place.
- File operations remain restricted to `/storage/emulated/0`; destructive operations continue to require explicit confirmation in the Safari UI. The native diagnostic browser remains read-only for system paths and partition inspection.
- The native TV Files screen now uses a dark iOS Files-style list, supports selection and bulk actions, create-folder, rename, copy, move, permanent delete, file details, text preview and APK installation for user storage. System/vendor paths and partition inspection remain read-only; user-storage writes are restricted by the existing path-validation layer.
- Existing launcher, apps, favorites, weather, Assistant, terminal, text input, pairing, keyboard, ROOT diagnostics and APK transfer code are retained.
- Upgrade identity is preserved: package `com.radik.ios.tv`, version code 40, and the same release certificate SHA-256 as 0.6.4.
- CI runs assistant-core unit tests, Android lint, release APK build, package/version checks and signing-certificate verification. Physical-TV validation is still required for Android 14 consent lifecycle, WebRTC reconnection, touch accuracy and file operations.


## Radik iOS 0.6.7 — исправления управления и проводника

- Версия 0.6.7, versionCode 42; пакет остаётся `com.radik.ios.tv`, подпись сохраняется прежним ключом выпуска.
- В списке приложений Safari Remote добавлена отдельная кнопка звезды. Избранное записывается в те же SharedPreferences, что и избранное на телевизоре.
- Для перемещения файлов и папок в Safari Remote добавлен навигационный выбор папки: переход внутрь, подъём на уровень выше и подтверждение «Переместить сюда». Ручной ввод пути для перемещения не требуется.
- Строки имён в Safari-проводнике ограничены одной строкой с многоточием; кнопка выбора больше не вытесняет имя и не вызывает перенос по буквам.
- Передача событий сенсорного указателя сериализована. Промежуточные события движения объединяются в последнее актуальное положение, а отпускание пальца ждёт завершения движения и гарантированно отправляет UP при pointercancel.
- Нативный проводник телевизора переведён с однообразного вертикального списка на яркие двухколоночные Metro-плитки с крупным белым контуром фокуса и отдельной панелью сведений/действий. Для перемещения на ТВ добавлен выбор папки по списку каталогов.
- Сохранены пакет, release signing certificate, root-защита путей и подтверждения удаления. Системные и vendor-разделы остаются только для чтения.
- CI проверяет unit tests, Android lint, release APK, package/version и signing certificate. Реальная задержка и работа сенсорного управления должны быть дополнительно проверены на телевизоре и iPhone; успешная сборка не является подтверждением физического теста.


## Radik iOS 0.6.8 — исправление пустых имён в ТВ-проводнике

- Название элемента в плитке ТВ-проводника теперь имеет фиксированную высоту 42dp вместо 0dp с весом, чтобы Android корректно измерял текст во вложенной GridLayout/LinearLayout.
- Текст названия принудительно белый, видимый, с font padding; две строки и многоточие сохранены.
- Пакет, ключ подписи и функции 0.6.7 сохранены; versionCode 43.
- CI проверяет unit tests, lint, APK и подпись; отображение проверяется на физическом ТВ после установки.


## Radik iOS 0.6.9 — direct remote input
- Remote navigation pipeline: iPhone Safari button → TV's local HTTP server → one persistent `app_process` input injector.
- Removed per-command shell fallback from navigation keys; this fallback could start a fresh Android shell process and add seconds.
- The persistent injector receives key events over stdin; the server no longer waits up to 100 ms for an acknowledgement before responding.
- Browser-side command queue and localStorage sequence bookkeeping are removed; the TV server serializes the short input hand-off.
- The displayed command latency measures the HTTP hand-off/acknowledgement, not the time for the video app to finish rendering the next movie card.
- Package identity remains `com.radik.ios.tv`; versionCode 44, versionName `Radik iOS 0.6.9`.
- Physical TV testing is still required to confirm real-world card navigation latency and button behavior.
