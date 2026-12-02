package com.radik.assistant

/**
 * Offline Russian command parser. It is intentionally deterministic and allow-listed:
 * recognized text becomes a typed intent, never executable code.
 */
class AssistantIntentParser {
    fun parse(input: String): ParseResult {
        val phrase = normalize(input)
        if (phrase.isBlank()) return ParseResult.NotRecognized

        exact(phrase, setOf("домой", "на главный экран", "открой главный экран"))?.let {
            return matched(AssistantIntent.KeyCommand("HOME"))
        }
        exact(phrase, setOf("назад", "вернись назад"))?.let {
            return matched(AssistantIntent.KeyCommand("BACK"))
        }
        exact(phrase, setOf("выключи телевизор", "усыпи телевизор", "переведи телевизор в сон",
            "включи телевизор", "разбуди телевизор", "проснись"))?.let {
            return matched(AssistantIntent.KeyCommand("POWER"))
        }
        if (phrase.matches(Regex(".*\\b(пауза|поставь на паузу|приостанови видео|останови видео)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PAUSE"))
        }
        if (phrase.matches(Regex(".*\\b(продолжи|возобнови|воспроизведи|сними с паузы)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PLAY"))
        }
        if (phrase.matches(Regex(".*\\b(следующее видео|следующая серия|следующий трек|следующее)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("NEXT"))
        }
        if (phrase.matches(Regex(".*\\b(предыдущее видео|предыдущая серия|предыдущий трек|предыдущее)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("PREVIOUS"))
        }
        if (phrase.matches(Regex(".*\\b(выключи звук|отключи звук|без звука|заглуши)\\b.*"))) {
            return matched(AssistantIntent.SetMute(true))
        }
        if (phrase.matches(Regex(".*\\b(включи звук|верни звук|сними без звука)\\b.*"))) {
            return matched(AssistantIntent.SetMute(false))
        }
        if (phrase.matches(Regex(".*\\b(громче|прибавь звук|увеличь громкость)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("VOL_UP"))
        }
        if (phrase.matches(Regex(".*\\b(тише|убавь звук|уменьши громкость)\\b.*"))) {
            return matched(AssistantIntent.KeyCommand("VOL_DOWN"))
        }

        val volume = Regex("громкость(?: на)?\\s*(\\d{1,3})\\s*(?:процент(?:ов|а)?|%)").find(phrase)
        if (volume != null) {
            val value = volume.groupValues[1].toIntOrNull() ?: return ParseResult.NotRecognized
            return if (value in 0..100) matched(AssistantIntent.SetVolume(value)) else
                ParseResult.NeedsClarification("Громкость должна быть от 0 до 100 процентов.")
        }

        val seek = Regex("(?:перемотай|перемотка)\\s*(назад|вперед|вперёд)?\\s*(?:на)?\\s*(\\d{1,3})\\s*(секунд(?:у|ы)?|сек|минут(?:у|ы)?|мин)").find(phrase)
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

        val search = Regex("^(?:найди в интернете|поищи в интернете|найди|поищи)\\s+(.+)$").find(phrase)
        if (search != null) {
            val query = search.groupValues[1].trim()
            if (query.isNotBlank()) return matched(AssistantIntent.WebSearch(query))
        }

        val app = Regex("^(?:пожалуйста )?(?:радик )?(?:открой|запусти|включи)(?: приложение)?\\s+(.+)$").find(phrase)
        if (app != null) {
            val name = app.groupValues[1].trim()
            if (name.isBlank()) return ParseResult.NeedsClarification("Какое приложение открыть?")
            return matched(AssistantIntent.LaunchApp(name))
        }

        return ParseResult.NotRecognized
    }

    private fun normalize(value: String): String = value.lowercase()
        .replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}%\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun exact(value: String, candidates: Set<String>): String? = value.takeIf { it in candidates }

    private fun matched(intent: AssistantIntent) = ParseResult.Matched(intent)
}
