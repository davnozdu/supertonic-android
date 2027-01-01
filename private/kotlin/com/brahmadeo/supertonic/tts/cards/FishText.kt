package com.brahmadeo.supertonic.tts.cards

/** Чистая часть Fish Audio: абзацы собираются в запросы, а готовый звук режется обратно по времени слов. */
internal object FishText {
    /** Слово ответа и время его начала и конца, секунды от начала всего звука. */
    class Word(val text: String, val start: Double, val end: Double)

    /** Сервис ударений не понимает: знак рвёт слово. «+» перед гласной ставят наши словари. */
    fun clean(text: String) = text.replace("\u0301", "").replace(Regex("\\+(?=[аеёиоуыэюяАЕЁИОУЫЭЮЯ])"), "").trim()

    /** Абзацы подряд до [limit] знаков: меньше запросов (у бесплатной S3 Pro каждый долго ждёт очереди) и ровнее интонация. */
    fun groups(paragraphs: List<String>, limit: Int = 900): List<IntRange> {
        val out = ArrayList<IntRange>(); var from = 0; var size = 0
        for (i in paragraphs.indices) {
            if (i > from && size + paragraphs[i].length > limit) { out += from until i; from = i; size = 0 }
            size += paragraphs[i].length
        }
        if (from < paragraphs.size) out += from until paragraphs.size
        return out
    }

    /** Предложения вместе со знаками: в каждом ищется место события. */
    fun sentences(text: String): List<String> = text.split(Regex("(?<=[.!?…])\\s+(?=[^\\p{Ll}])")).fold(ArrayList<String>()) { out, s ->
        // Одинокое указание относится к следующей фразе, хвост без букв — к прежней.
        if (out.isNotEmpty() && (letters(out.last()) == 0 || letters(s) == 0)) out[out.lastIndex] += " $s" else out += s
        out
    }

    /** Указания интонации в квадратных скобках сервис не произносит. */
    fun plain(text: String) = text.replace(Regex("\\[[^\\[\\]]*] ?"), "").trim()

    private fun letters(s: String) = plain(s).count { it.isLetterOrDigit() }

    /**
     * Границы кусков [parts] в звуке, секунды: по одной между соседними. Считаются буквы, а не слова: «ель-красавицу» сервис может
     * вернуть одним словом или двумя. null: сервис прочитал не тот текст, резать нельзя.
     */
    fun cuts(parts: List<String>, words: List<Word>): List<Double>? {
        val spoken = words.filter { letters(it.text) > 0 }
        if (parts.sumOf(::letters) != spoken.sumOf { letters(it.text) }) return null
        val out = ArrayList<Double>(); var need = 0; var have = 0; var w = 0
        for (part in parts.dropLast(1)) {
            need += letters(part)
            while (have < need) have += letters(spoken[w++].text)
            if (have != need || w == 0 || w >= spoken.size) return null
            val gap = spoken[w].start - spoken[w - 1].end
            // Конец слова сервис отмечает рано, хвост согласной звучит дальше: пауза достаётся ушедшему куску.
            out += (spoken[w - 1].end + gap.coerceAtLeast(0.0) * 0.7).coerceAtLeast(out.lastOrNull() ?: 0.0)
        }
        return out
    }
}
