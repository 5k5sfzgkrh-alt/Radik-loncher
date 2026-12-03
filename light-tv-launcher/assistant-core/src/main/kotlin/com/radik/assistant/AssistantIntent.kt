package com.radik.assistant

/**
 * Platform-neutral intents. This module never executes shell commands, Android Intents,
 * network requests, or TV actions; the host app must explicitly map approved intents.
 */
sealed interface AssistantIntent {
    data class LaunchApp(val spokenName: String) : AssistantIntent
    data class KeyCommand(val command: String) : AssistantIntent
    data class SetVolume(val percent: Int) : AssistantIntent
    data class SetMute(val muted: Boolean) : AssistantIntent
    data class SeekRelative(val direction: Direction, val amount: Int, val unit: TimeUnit) : AssistantIntent
    data class WebSearch(val query: String) : AssistantIntent

    enum class Direction { BACKWARD, FORWARD }
    enum class TimeUnit { SECONDS, MINUTES }
}

sealed interface ParseResult {
    data class Matched(val intent: AssistantIntent, val confirmationRequired: Boolean = true) : ParseResult
    data class NeedsClarification(val prompt: String) : ParseResult
    data object NotRecognized : ParseResult
}
