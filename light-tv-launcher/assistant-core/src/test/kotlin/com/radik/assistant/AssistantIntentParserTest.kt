package com.radik.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AssistantIntentParserTest {
    private val parser = AssistantIntentParser()

    @Test fun parsesNavigationAndPlayback() {
        assertEquals(AssistantIntent.KeyCommand("HOME"), matched("На главный экран"))
        assertEquals(AssistantIntent.KeyCommand("PAUSE"), matched("Поставь на паузу"))
        assertEquals(AssistantIntent.KeyCommand("PLAY"), matched("Продолжи воспроизведение"))
        assertEquals(AssistantIntent.KeyCommand("NEXT"), matched("Следующее видео"))
    }

    @Test fun parsesVolumeAndMute() {
        assertEquals(AssistantIntent.SetVolume(35), matched("Громкость 35 процентов"))
        assertEquals(AssistantIntent.SetMute(true), matched("Выключи звук"))
        assertEquals(AssistantIntent.KeyCommand("VOL_DOWN"), matched("Сделай тише"))
    }

    @Test fun validatesVolumeBounds() {
        assertIs<ParseResult.NeedsClarification>(parser.parse("Громкость 120 процентов"))
    }

    @Test fun parsesExactSeekWithoutPretendingItIsAKeyEvent() {
        assertEquals(
            AssistantIntent.SeekRelative(AssistantIntent.Direction.BACKWARD, 2, AssistantIntent.TimeUnit.MINUTES),
            matched("Перемотай назад на 2 минуты")
        )
    }

    @Test fun parsesAppAndWebSearch() {
        assertEquals(AssistantIntent.LaunchApp("YouTube"), matched("Открой приложение YouTube"))
        assertEquals(AssistantIntent.WebSearch("погода в Краснодаре"), matched("Найди в интернете погода в Краснодаре"))
    }

    @Test fun rejectsUnknownAndUnsafeText() {
        assertEquals(ParseResult.NotRecognized, parser.parse("выполни rm -rf /"))
    }

    private fun matched(text: String): AssistantIntent =
        (parser.parse(text) as ParseResult.Matched).intent
}
