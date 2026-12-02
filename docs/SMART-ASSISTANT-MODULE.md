# Radik Smart Assistant — isolated core module

## Purpose

This branch builds the assistant's offline intent engine separately from the Radik launcher. The module is a plain Kotlin/JVM library: it has no Android dependency, no network client, no shell execution, and no direct TV control.

## Current implementation

- Russian text normalization (case, ё/е, punctuation and whitespace).
- Allow-listed intents for Home/Back, playback, volume, mute, power, app launch, seek and web search.
- Explicit volume bounds and clarification for invalid values.
- Typed seek requests retain the requested duration; they are not silently converted to an arbitrary number of media-key presses.
- Unknown or command-like shell text is rejected as unrecognized.
- Every matched intent requires confirmation by default.

## Important limits

This is a deterministic command parser, not ChatGPT and not a local large language model. It does not answer arbitrary questions, reason freely, or browse the web. A later Safari client may open a search engine for a WebSearch intent, but that is not implemented in this core module.

Exact seek intents are recognized, but the current Radik remote only exposes Android media-key events. Exact seeking needs a supported player-specific API or verified accessibility/remote protocol. Until that exists, the host must report that exact seeking is unavailable rather than pretend a key press equals the requested time.

App names must be resolved against the TV's installed-app allowlist by the host. This module does not accept package names from speech as executable identifiers.

## Build and tests

From light-tv-launcher/:

    gradle --no-daemon :assistant-core:test :assistant-core:check

GitHub Actions runs this module independently in the radik-smart-assistant-module branch. The Android app does not depend on this module yet; integration is intentionally deferred until the module build and behavior are reviewed and approved.

## Integration gate

1. Confirm all unit tests pass.
2. Review intent coverage and ambiguous phrases.
3. Add a host-side adapter that maps only known intent types to existing protected Radik endpoints.
4. Keep confirmation before actions that change TV state.
5. Reject exact seek if no verified player control is available.
6. Test Safari speech/dictation fallback and the TV's actual response.
7. Only then add the dependency to the app and build a signed APK.