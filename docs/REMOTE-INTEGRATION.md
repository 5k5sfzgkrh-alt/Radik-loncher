# Интеграция Radiq Remote: myRemote + ADB Remote

## Исходные проекты

- myRemote: https://github.com/IlyasKhallouki/myRemote
  - Upstream commit: `3a6f89878d2389a91cb9c5b334d4e3fac4d6e4a2`
  - SwiftUI iPhone-пульт на Android TV Remote Protocol, Bonjour discovery, D-pad, media keys, macros и Live Activity.
  - В upstream на момент фиксации нет файла LICENSE. Код не копировать и не включать в сборки до получения явной лицензии/разрешения автора. Submodule оставлен как ссылка на upstream, не как разрешение на использование.
- ADB Remote: https://github.com/joonshakya/adb-remote
  - Upstream commit: `7e8e7130a01599795d5de73c7d3e7e6948dc7978`
  - GPL-3.0. Содержит iOS/Android клиенты, AdbKit, pairing для Wireless debugging, scrcpy screen transport, pointer injection, app/file management, Android TV viewer и AirPlay receiver.
  - Перед переносом исходников/сборкой требуется сохранить GPL-3.0, THIRD_PARTY_NOTICES и все лицензии встроенных компонентов. Не смешивать бинарные/исходные компоненты с закрытыми частями без проверки совместимости лицензий.

## Целевое устройство

- SmartTV235X / Product SmartTV2352E_DEV
- HiSilicon Hi3751V553, board bigfish
- Android 14 / SDK 34
- RAM около 1 ГБ
- Root уже получен; Wi-Fi debugging включён; пользователь управляет с iPhone, ПК нет.

## Текущая реализация в Radik Launcher

В Android-модуле уже существуют:
- RadiqRemoteService: локальный HTTP-пульт с QR-парой, токеном доступа, API команд/состояния и захватом экрана.
- RemoteControlActivity: экран QR-подключения.
- RootMouseInjector: системный SOURCE_MOUSE инжектор, работающий через root app_process.
- RadiqKeyboardService: IME для ввода текста.

Эти компоненты являются основной интеграционной точкой. Не заменять их целиком чужим кодом и не добавлять второй конкурирующий HTTP-сервер.

## План адаптации

1. Сохранить текущие кнопки Back/Home/Power/Volume/Media, QR pairing, токен, sequence guard и существующий AirPlay.
2. Сначала реализовать и протестировать ADB pairing/connect для Android 14 Wireless debugging (pairing endpoint отдельно от обычного ADB connect endpoint). Не хранить pairing-коды, приватные ключи или токены в репозитории/логах.
3. Перенести модель событий тачпада: tap/click, drag, two-finger scroll, two-finger tap=Back; использовать существующий RootMouseInjector и штатный указатель, не рисовать постоянный overlay, если системная инъекция работает.
4. Экран ТВ отдавать по локальной сети с адаптивным качеством и ограничением частоты кадров, чтобы не перегружать 1 ГБ RAM; scrcpy запускать по запросу и завершать при выходе.
5. Интегрировать отправку текста через IME/ADB, не полагаться только на adb shell input text (он не гарантирует Unicode).
6. Добавить безопасные операции с приложениями и файлами: просмотр по умолчанию read-only; удаление/установка только после явного подтверждения; системные разделы не изменять.
7. Проверить работу на реальном Hi3751V553: reconnect, latency, мышь, D-pad, жесты, screen stream, ввод кириллицы, RAM/CPU и сохранность AirPlay.

## Важные ограничения

- myRemote использует Android TV Remote Protocol, а не ADB. На панели может не быть совместимого сервиса/Bonjour объявления; проверять отдельно.
- ADB Remote использует прямое ADB-подключение и доставляет вспомогательные компоненты на ТВ. Возможность каждой функции зависит от прошивки, root, SELinux, доступных портов и кодеков.
- Сборка iOS-приложения и APK для ТВ — разные цели. SwiftUI исходники не являются частью Android APK. iPhone-клиент должен оставаться отдельным iOS target/проектом в этом репозитории.
- На первом этапе upstream-проекты подключены как git submodules для фиксации исходных версий; это не означает, что они уже собраны или интегрированы в APK.
