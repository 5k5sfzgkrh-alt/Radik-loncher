package com.radik.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AssistantIntentParserTest {
    private val parser = AssistantIntentParser()

    @Test fun parsesNavigationAndPlayback() {
        assertEquals(AssistantIntent.KeyCommand("HOME"), matched("На главный экран"))
        assertEquals(AssistantIntent.KeyCommand("PAUSE"), matched("Поставь на паузу"))
        assertEquals(AssistantIntent.KeyCommand("PLAY"), matched("Продолжи воспроизведение"))
        assertEquals(AssistantIntent.KeyCommand("NEXT"), matched("Следующее видео"))
        assertEquals(AssistantIntent.KeyCommand("BACK"), matched("Вернись назад"))
    }

    @Test fun understandsNaturalRussianTvPhrases() {
        assertEquals(AssistantIntent.KeyCommand("POWER"), matched("Выключи ТВ"))
        assertEquals(AssistantIntent.KeyCommand("VOL_DOWN"), matched("Сделай потише"))
        assertEquals(AssistantIntent.KeyCommand("VOL_UP"), matched("Погромче"))
        assertEquals(AssistantIntent.LaunchApp("youtube"), matched("Включи ютуб"))
        assertEquals(AssistantIntent.LaunchApp("vk video"), matched("Запусти ВК Видео"))
    }

    @Test fun parsesVolumeAndMute() {
        assertEquals(AssistantIntent.SetVolume(35), matched("Громкость 35 процентов"))
        assertEquals(AssistantIntent.SetVolume(25), matched("Громкость на 25"))
        assertEquals(AssistantIntent.SetMute(true), matched("Выключи звук"))
        assertEquals(AssistantIntent.SetMute(false), matched("Верни звук"))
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
        assertEquals(AssistantIntent.LaunchApp("youtube"), matched("Открой приложение YouTube"))
        assertEquals(AssistantIntent.WebSearch("погода в краснодаре"), matched("Найди в интернете погода в Краснодаре"))
        assertEquals(AssistantIntent.WebSearch("погода в краснодаре"), matched("Проверь погоду"))
    }

    @Test fun parsesMovieAndSeriesRecommendations() {
        assertEquals(
            AssistantIntent.WebSearch("лучшие фильмы рекомендации рейтинг по жанрам"),
            matched("Посоветуй фильм")
        )
        assertEquals(
            AssistantIntent.WebSearch("сериал фантастика лучшие рекомендации рейтинг"),
            matched("Подбери сериал фантастика")
        )
        assertEquals(
            AssistantIntent.WebSearch("фильмы с томом крузом рекомендации рейтинг"),
            matched("Найди фильм с Томом Крузом")
        )
    }

    @Test fun everyExecutableIntentRequiresConfirmation() {
        val result = parser.parse("Открой YouTube")
        assertTrue((result as ParseResult.Matched).confirmationRequired)
    }

    @Test fun rejectsUnknownAndUnsafeText() {
        assertEquals(ParseResult.NotRecognized, parser.parse("выполни rm -rf /"))
    }

    private fun matched(text: String): AssistantIntent =
        (parser.parse(text) as ParseResult.Matched).intent
}
