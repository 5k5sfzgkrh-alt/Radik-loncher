# Android TTS Diagnostics 0.1

Standalone, read-only Android TV utility for inspecting installed TextToSpeech engines and Russian voices.

- Does not change the default TTS engine or system settings.
- Does not install, remove, or disable packages.
- Does not require root, network, or storage permissions.
- Lists installed TTS services, the secure default-engine setting, Russian language support, and available Russian Voice metadata.
- Can play one short test phrase using the system-default TTS engine.
- Shares a plain-text diagnostic report through Android's share sheet.

Build:
`gradle --no-daemon lintDebug assembleDebug`

Package: `com.radik.ttsdiagnostics`
