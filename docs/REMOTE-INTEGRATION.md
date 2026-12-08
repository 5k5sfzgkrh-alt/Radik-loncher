# Radik Control: Safari + ADB Remote + myRemote protocol

## Назначение

Пульт работает как локальный веб-интерфейс в Safari на iPhone. Отдельное iOS-приложение не создаётся. Android-модуль Radik Launcher запускает один фоновый сервис, который раздаёт веб-пульт и принимает команды только с корректным токеном сопряжения.

## Текущая реализация в этой ветке

- `RadikControlService` — локальный HTTP-сервис, QR-ссылка, стабильный случайный токен, sequence guard, watchdog и запуск после перезагрузки.
- Safari UI — D-pad, Back/Home/Power/Volume/Media, ввод текста, режим мыши и кино-жестов, просмотр экрана, APK transfer.
- `RootMouseInjector` — системные события `SOURCE_MOUSE`, чтобы управлять настоящим указателем телевизора.
- ADB Remote `InputServer` и `Main` — перенесены в Android APK под GPL-3.0; сервис запускает их через root `app_process` для быстрых key/text/touch событий. При ошибке доступен fallback на штатный Android `input`.
- Веб-раздел «Приложения» — список установленных приложений с запуском.
- Веб-раздел «Файлы» — root-backed просмотр каталогов, включая доступные системные пути. Пока только чтение; никаких удалений, переименований или записи через браузер.
- myRemote / Android TV Remote Protocol — добавлена проверка доступности локальных портов 6466/6467. Это только проверка совместимости; взаимная TLS-аутентификация, pairing и отправка команд через протокол ещё не реализованы. Пока протокол недоступен/не сопряжён, команды идут через ADB/root.
- Существующий AirPlay receiver `io.github.jqssun.airplay` не удаляется и не заменяется.

## Целевой телевизор

- SmartTV235X / Product SmartTV2352E_DEV
- HiSilicon Hi3751V553, board `bigfish`
- Android 14 / SDK 34, RAM около 1 ГБ
- Root уже получен; Wi-Fi debugging включён; пользователь управляет с iPhone.

## Что нужно проверить на телевизоре

1. Установить APK и проверить, что QR ведёт на Safari, а ссылка остаётся стабильной после перезапуска.
2. Проверить список приложений и запуск обычных/Leanback-приложений.
3. Проверить чтение `/storage/emulated/0`, `/system`, `/vendor` и `/boot` (если путь существует и root разрешает чтение).
4. Проверить, что ADB Remote InputServer стартует как `READY`; затем проверить D-pad, ввод кириллицы и тач.
5. Проверить настоящий системный курсор через RootMouseInjector, drag и двухпальцевую прокрутку.
6. Проверить трансляцию экрана и нагрузку CPU/RAM. На 1 ГБ RAM screen polling нужно использовать только по запросу.
7. Проверить endpoint `/protocol/status`. Открытый порт 6466 сам по себе не означает успешное TLS-сопряжение; перед включением этого транспорта требуется пройти pairing и handshake на целевой прошивке.

## Ограничения и безопасность

- Все веб-маршруты требуют токен из QR-ссылки. Токен остаётся в локальных SharedPreferences и не коммитится в Git.
- Файловый браузер в этой версии read-only. Путь абсолютный, ограничен по длине, не принимает сегменты `..` и передаётся root shell только после shell-экранирования.
- Установка APK остаётся двухэтапной: загрузка/проверка и отдельный запрос системного установщика.
- Не включать удаление/отключение системных пакетов через Safari до отдельного аудита и подтверждения пользователя.
- myRemote upstream не содержит LICENSE в зафиксированном коммите. Пользователь сообщил, что автор дал разрешение; это разрешение не заменяет публичную лицензию и его условия/атрибуцию следует сохранить отдельно.
- ADB Remote helper лицензирован GPL-3.0. При распространении бинарников и производных исходников соблюсти GPL-3.0 и сохранить исходники/уведомления. Полный текст лицензии уже есть в корневом `LICENSE`.


## Radik 0.3.10 — low-memory Safari file manager

- File operations are integrated into the existing `RadikControlService`; no second server or runtime is added.
- Browser uploads use sequential 48 KiB chunks, with a 128 MiB per-file limit. The TV does not load the complete upload into RAM.
- Mutations are restricted to canonical paths inside `/storage/emulated/0`. `/system`, `/vendor`, boot-related paths and other partitions remain read-only in Safari.
- Supported operations: create folder, upload, streamed download (up to 512 MiB with a 16 KiB buffer), rename, copy, move, and move to the hidden `.RadikTrash` folder instead of permanent deletion.
- Uploads use temporary `.radik-upload-*.part` files and are renamed into place only after all expected bytes arrive. Incomplete uploads are cancelled or expired.
- At most two upload sessions are accepted; the UI sends one file sequentially. No thumbnails, media indexing, background scanning, WebDAV or archive extraction are added.
- Copy/move destinations must be inside internal shared storage and must not overwrite an existing file.
- The paired QR token remains required for every file endpoint. Keep the service LAN-only; do not expose its port to the internet.
- TV-side validation is still required: test upload/download, Unicode names, folder operations, large-file interruption, free-space handling, and confirm system/vendor paths reject all mutations.


## Radik 0.3.11 — weather refresh reliability

- Open-Meteo is now the direct weather source; the previous ProjectEOL MCP handshake and its extra request/timeout path were removed.
- City coordinates are cached locally and resolved again only when the city changes or the cache is missing.
- Successful forecasts refresh every 30 minutes. Failed requests retry after 5 minutes while the launcher is active.
- Manual refresh is queued if another request is already running; stale values remain visible with an explicit refresh-error status instead of being presented as fresh.
- Weather network work runs on a background-priority thread with bounded HTTP timeouts; no polling loop or persistent worker is added.
- Verify on TV: manual refresh, 30-minute refresh, temporary network loss and recovery, city changes, and status text.
