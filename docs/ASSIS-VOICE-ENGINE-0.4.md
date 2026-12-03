# Assis voice engine 0.4

## Intended behavior

- Safari Remote remains the user-facing interface; no overlay, floating panel, or extra TV screen is added.
- The foreground `RadikControlService` remains the command endpoint while another TV app is in the foreground.
- Every command response is returned as text to Safari independently of whether TV speech is available.
- TV speech is best-effort only. It must not interrupt or overlap movie, video, music, or other app audio.
- Before speaking, the service checks active Android playback configurations and the legacy music-active signal.
- If another playback stream is active, the assistant response is not spoken and is not queued for later playback.
- If Android audio state cannot be queried, speech is suppressed (fail closed).
- If another playback stream starts during an utterance, the playback callback stops the assistant utterance.
- The assistant does not request audio focus, duck media, mute media, or pause playback for speech.

## TTS engine selection

1. Installed RHVoice engine is tried first when present.
2. Android's configured default TTS engine is tried next.
3. Other installed Android TTS engines are tried as fallback.
4. Russian language support is required for an engine to be accepted.
5. The app does not bundle or silently install a voice engine or voice package. RHVoice and its Russian voice data must be installed separately by the user.

A male-sounding Russian voice is selected only when the installed engine exposes recognizable voice metadata; otherwise the engine's default Russian voice is used.

## Verification required

- Build and run Android unit tests and lint.
- On the target TV, test with a Russian RHVoice voice package installed and with the stock engine only.
- Start a movie/video and issue several Safari assistant commands: text must appear on iPhone, with no assistant speech.
- Start music in another app and repeat the test.
- Stop playback, issue a command, and verify that the TV can speak the answer.
- Start playback during an assistant utterance and verify that the utterance stops promptly.
- Verify that speech failure never blocks command execution or the text response in Safari.
- Verify Safari remains connected while a different TV app is in the foreground.

No system files, user data, or existing stable installation are modified by this branch.
