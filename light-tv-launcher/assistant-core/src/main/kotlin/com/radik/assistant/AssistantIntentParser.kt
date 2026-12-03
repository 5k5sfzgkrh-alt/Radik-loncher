package com.radik.assistant

/**
 * Offline Russian command parser. It is intentionally deterministic and allow-listed:
 * recognized text becomes a typed intent, never executable code.
 */
class AssistantIntentParser {
    fun parse(input: String): ParseResult {
        val phrase = normalize(input)
        if (phrase.isBlank()) return ParseResult.NotRecognized

        exact(phrase, setOf("домой", "на главный экран", "открой главный экран", "вернись на главный экран"))?.let {
            return matched(AssistantIntent.KeyCommand("HOME"))
        }
        exact(phrase, setOf("назад", "вернись назад", "шаг назад"))?.let {
            return matched(AssistantIntent.KeyCommand("BACK"))
        }
        exact(phrase, setOf(
            "выключи телевизор", "выключи тв", "усыпи телевизор", "усыпи тв",
            "переведи телевизор в сон", "переведи тв в сон",
            "включи телевизор", "включи тв", "разбуди телевизор", "разбуди тв", "проснись"
        ))?.let {
            return matched(AssistantIntent.KeyCommand("POWER"))
        }
        if (phrase.matches(Regex(".*\\b(пауза|поставь на паузу|поставь видео на паузу|приостанови видео|останови видео|останови воспроизведение)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PAUSE"))
        }
        if (phrase.matches(Regex(".*\\b(продолжи|продолжай|возобнови|воспроизведи|сними с паузы|продолжи видео|включи воспроизведение)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PLAY"))
        }
        if (phrase.matches(Regex(".*\\b(следующее видео|следующая серия|следующий трек|следующее)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("NEXT"))
        }
        if (phrase.matches(Regex(".*\\b(предыдущее видео|предыдущая серия|предыдущий трек|предыдущее)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PREVIOUS"))
        }
        if (phrase.matches(Regex(".*\\b(выключи звук|отключи звук|без звука|заглуши|убери звук)\\b.*"))) {
            return matched(AssistantIntent.SetMute(true))
        }
        if (phrase.matches(Regex(".*\\b(включи звук|верни звук|сними без звука)\\b.*"))) {
            return matched(AssistantIntent.SetMute(false))
        }
        if (phrase.matches(Regex(".*\\b(громче|погромче|сделай громче|прибавь звук|увеличь громкость)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("VOL_UP"))
        }
        if (phrase.matches(Regex(".*\\b(тише|потише|сделай потише|убавь звук|уменьши громкость)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("VOL_DOWN"))
        }

        val volume = Regex("громкость(?: на)?\\s*(\\d{1,3})\\s*(?:процент(?:ов|а)?|%)?").find(phrase)
        if (volume != null) {
            val value = volume.groupValues[1].toIntOrNull() ?: return ParseResult.NotRecognized
            return if (value in 0..100) matched(AssistantIntent.SetVolume(value)) else
                ParseResult.NeedsClarification("Громкость должна быть от 0 до 100 процентов.")
        }

        val seek = Regex("(?:перемотай|перемотка|мотай)\\s*(назад|вперед|вперёд)?\\s*(?:на)?\\s*(\\d{1,3})\\s*(секунд(?:у|ы)?|сек|минут(?:у|ы)?|мин)").find(phrase)
        if (seek != null) {
            val directionText = seek.groupValues[1]
            val amount = seek.groupValues[2].toIntOrNull() ?: return ParseResult.NotRecognized
            if (amount !in 1..120) return ParseResult.NeedsClarification("Укажи шаг перемотки от 1 до 120.")
            val unitText = seek.groupValues[3]
            val unit = if (unitText.startsWith("мин")) AssistantIntent.TimeUnit.MINUTES else AssistantIntent.TimeUnit.SECONDS
            val direction = if (directionText == "назад") AssistantIntent.Direction.BACKWARD else AssistantIntent.Direction.FORWARD
            return matched(AssistantIntent.SeekRelative(direction, amount, unit))
        }
        if (phrase.contains("перемот")) {
            val direction = if (phrase.contains("назад")) AssistantIntent.Direction.BACKWARD else AssistantIntent.Direction.FORWARD
            return matched(AssistantIntent.KeyCommand(if (direction == AssistantIntent.Direction.BACKWARD) "SEEK_BACK" else "SEEK_FORWARD"))
        }

        // Movie discovery opens current web results on the paired iPhone.
        // The TV parser intentionally does not claim to generate personalized recommendations offline.
        val movieRequest = Regex("^(?:посоветуй|подбери|порекомендуй|найди|поищи)\\s+(?:мне\\s+)?(?:какой\\s-нибудь\\s+)?(фильм|кино|сериал|мультфильм)(?:\\s+(.+))?$").find(phrase)
        if (movieRequest != null) {
            val kind = movieRequest.groupValues[1]
            val detail = movieRequest.groupValues.getOrNull(2).orEmpty().trim()
            val query = when {
                detail.isNotBlank() -> (if (kind == "фильм" || kind == "кино") "фильмы" else kind) + " " + detail + if (kind == "сериал") " лучшие рекомендации рейтинг" else " рекомендации рейтинг"
                kind == "сериал" -> "лучшие сериалы рекомендации рейтинг"
                kind == "мультфильм" -> "лучшие мультфильмы рекомендации рейтинг"
                else -> "лучшие фильмы рекомендации рейтинг по жанрам"
            }
            return matched(AssistantIntent.WebSearch(query))
        }
        val movieBy = Regex("^(?:найди|поищи|подбери)\\s+(?:мне\\s+)?(?:фильм|кино|сериал)\\s+(.+)$").find(phrase)
        if (movieBy != null) {
            return matched(AssistantIntent.WebSearch("фильмы " + movieBy.groupValues[1] + " рекомендации рейтинг"))
        }

        val search = Regex("^(?:найди в интернете|поищи в интернете|найди|поищи|проверь в интернете|проверь|посмотри в интернете|посмотри)\\s+(.+)$").find(phrase)
        if (search != null) {
            val query = search.groupValues[1].trim()
            if (query.isNotBlank()) return matched(AssistantIntent.WebSearch(expandSearchQuery(query)))
        }
        if (phrase in setOf("погода", "проверь погоду", "какая погода", "температура")) {
            return matched(AssistantIntent.WebSearch("погода в краснодаре"))
        }
        val directInfo = Regex("^(?:погода в|какая погода|сколько градусов|какая температура|что такое|кто такой|кто такая|где находится|какая версия)\\s+(.+)$").find(phrase)
        if (directInfo != null) {
            return matched(AssistantIntent.WebSearch(expandSearchQuery(phrase)))
        }

        val app = Regex("^(?:пожалуйста )?(?:радик )?(?:открой|запусти|включи)(?: приложение)?\\s+(.+)$").find(phrase)
        if (app != null) {
            var name = app.groupValues[1].trim()
            if (name.isBlank()) return ParseResult.NeedsClarification("Какое приложение открыть?")
            name = when (name) {
                "ютуб", "ютуб тв" -> "youtube"
                "вк видео" -> "vk video"
                "локалсенд" -> "localsend"
                "плеймаркет", "плей маркет" -> "play store"
                else -> name
            }
            return matched(AssistantIntent.LaunchApp(name))
        }

        return ParseResult.NotRecognized
    }

    private fun expandSearchQuery(query: String): String =
        if (query == "погоду" || query == "погода") "погода в краснодаре" else query

    private fun normalize(value: String): String = value.lowercase()
        .replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}%\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun exact(value: String, candidates: Set<String>): String? = value.takeIf { it in candidates }

    private fun matched(intent: AssistantIntent) = ParseResult.Matched(intent)
}
