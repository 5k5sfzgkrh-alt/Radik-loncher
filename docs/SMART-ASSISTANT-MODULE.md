# Асист для Radik — отдельная ветка разработки

## Назначение и поведение

Асист — простой русскоязычный помощник телевизора: подбор и поиск фильмов/сериалов, управление воспроизведением и доступными функциями ТВ. Не добавлять календарь, отдельные роли, сложные панели и фоновые тяжёлые службы.

Асист разрабатывается on `radik-smart-assistant-module`, separately from the production launcher. Its interaction model is based on the user's established usage patterns:

- Russian natural-language requests, short follow-ups and voice dictation from iPhone Safari.
- TV control: launch installed apps, navigation, playback, volume, mute, sleep/wake and media seeking.
- Practical technical help: troubleshooting Android TV, firmware and build checks, setup instructions.
- Поиск фильмов и сериалов по жанру, актёрам, названию и другим критериям; открытие актуальных результатов на iPhone в Safari.
- Поиск другой актуальной информации через веб.
- A conversational history that can be continued without repeating the immediate context.
- Safe-by-default behavior: show the proposed action and require a separate confirmation before executing it.
- No calendar feature; the user explicitly said it is not needed.
- Keep the 1 GB Android TV lightweight: do not run a language model on the TV.

## Implemented in this branch

### Platform-neutral command core

`assistant-core` is a Kotlin/JVM module without Android dependencies. It normalizes Russian text and maps a limited allow-list of phrases to typed intents. It does not execute shell commands or perform TV actions.

Recognized categories include Home/Back, playback, next/previous, volume, mute, power, app launch, seek and web search. The parser includes colloquial variants such as «сделай потише», «выключи ТВ», «включи ютуб», «проверь погоду» and defaults a bare weather request to Krasnodar based on the TV weather context. Every matched intent requires confirmation by default.

### Интерфейс Асиста в Safari

The Android control service serves a separate same-origin page at `/assistant?k=<pairing-token>`. The existing remote page has a link to open it. The page includes:

- Интерфейс с названием «Асист», русским диалогом и голосовым вводом там, где Safari его поддерживает.
- iPhone keyboard dictation fallback when browser speech recognition is unavailable.
- Conversation history saved locally in that Safari browser (up to 60 messages).
- A visible confirmation card before an action is sent to the TV.
- Connection status and a clear-history action.

### TV command adapter

The app depends on `:assistant-core`. The control service provides two token-protected endpoints:

- `POST /assistant/prepare`: parse text, resolve app names only against the TV's installed-app list, and create a one-minute pending command.
- `POST /assistant/execute`: consume the pending command once and execute only the server-stored typed intent.

The client cannot submit a package name or shell command for direct execution. Pending commands expire and are single-use. The adapter uses existing Radik launch, key, volume and mute methods.

## Current limitations — do not overstate capabilities

This is not yet a full ChatGPT-like reasoning assistant or an LLM. It does not generate free-form answers or summarize search results. Запросы о фильмах и сериалах, а также WebSearch открывают поисковые результаты Google в Safari на iPhone после подтверждения. Это пока именно веб-поиск, а не готовая подборка карточек фильмов: извлечение результатов, рейтингов, описаний и персональная рекомендация с объяснением ещё не реализованы.

Exact seeking is not guaranteed. The current TV adapter sends one standard media seek key and explicitly tells the user that the duration is controlled by the active player. Reliable seek-to-time requires a player-specific API or verified accessibility/remote protocol.

iOS Safari may not expose Web Speech Recognition. The interface falls back to the iPhone keyboard's microphone/dictation. Actual microphone behavior must be checked on the user's iPhone.

The TV has not yet been physically tested with this branch. A successful CI build is not proof of correct operation on the target television.

## Verification

The integration workflow runs:

    gradle --no-daemon :assistant-core:test :app:assembleDebug

It uploads a debug APK as a CI artifact for isolated testing. The debug variant has application ID `com.radik.launcher.tv.assistantdev` and uses port `8766`, so it can be installed beside production Radik without replacing it or occupying the production remote's port `8765`. This is not a signed production release.

## Принципы реализации

- Название в интерфейсе — только «Асист».
- iPhone/Safari выполняет голосовой и текстовый диалог и показывает результаты поиска.
- Телевизор выполняет только типизированные разрешённые команды.
- Не обещать точную перемотку, пробуждение, Bluetooth/Wi-Fi или системные настройки, пока конкретная функция не проверена на этом ТВ.
- Команды ТВ остаются с подтверждением; произвольные shell-команды не принимаются.
- Тяжёлая языковая модель на телевизоре не запускается.

## Next stages

1. Pass unit tests and Android integration compilation.
2. Review and fix compile/test findings.
3. Test the debug APK on the target TV and open the assistant page from the paired Safari remote.
4. Verify launch, volume, mute, Home/Back, sleep/wake and seek behavior with explicit confirmation.
5. Add a real web-search retrieval and answer layer, with sources and clear separation between facts and assumptions.
6. Add safe conversational context handling and controlled memory settings.
7. Only after user review, decide whether to merge/integrate into the production Radik branch.


## Latest integration verification

- GitHub Actions run: https://github.com/5k5sfzgkrh-alt/Radik-loncher/actions/runs/47057533664
- Result: success (assistant-core tests and Android debug APK compilation).
- Debug artifact: `radik-assistant-integration-debug`, approximately 2.47 MB.
- Tested on CI only; physical TV and iPhone Safari behavior still require manual testing.
