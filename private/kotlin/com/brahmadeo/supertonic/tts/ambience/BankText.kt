package com.brahmadeo.supertonic.tts.ambience

/** Слова и оценка близости для базы звуков — без Android, чтобы решение можно было проверить на компьютере. */
object BankText {
    /** Минимальная близость описаний, чтобы взять клип из базы: почти дословное совпадение. */
    const val MIN_SCORE = 0.7f
    /** И второй кандидат должен быть заметно хуже, иначе не угадываем. */
    const val MIN_MARGIN = 0.15f

    private val STOP = setOf("the", "and", "with", "for", "from", "into", "onto", "some", "very", "then", "that", "this")

    fun tokens(text: String): Set<String> = text.lowercase()
        .split(Regex("[^a-z0-9]+")).filter { it.length > 2 && it !in STOP }.toSet()

    private val STOP_RU = setOf("как", "его", "она", "они", "что", "это", "под", "над", "при", "или", "без", "для", "раз")

    /** Русские слова описания: основа — первые 5 букв (дверь/двери/дверью совпадают), ё = е. */
    fun tokensRu(text: String): Set<String> = text.lowercase().replace('ё', 'е')
        .split(Regex("[^а-я]+")).filter { it.length > 2 && it !in STOP_RU }.map { it.take(5) }.toSet()

    /** Есть ли в тексте русские слова (облако иногда пишет описание по-русски). */
    fun hasRussian(text: String): Boolean = tokensRu(text).isNotEmpty()

    /** Совпадение по объединению слов: одно лишнее слово уже снижает оценку, два — почти всегда отказ. */
    fun score(words: Set<String>, other: Set<String>): Float {
        if (words.isEmpty() || other.isEmpty()) return 0f
        val common = words.count { it in other }
        if (common == 0) return 0f
        return common.toFloat() / (words.size + other.size - common)
    }

    /** Ключ клипа базы, который подходит описанию: [bank] — вид -> (имя вида и его описание). */
    fun pick(words: Set<String>, bank: Map<String, String>, russian: Boolean = false): Pair<String, Float>? {
        if (words.isEmpty()) return null
        val scored = bank.asSequence().mapNotNull { (key, prompt) ->
            val other = if (russian) tokensRu(prompt) else tokens("$key $prompt")
            val score = score(words, other)
            if (score == 0f) null else key to score
        }.sortedByDescending { it.second }.toList()
        val best = scored.firstOrNull() ?: return null
        if (best.second < MIN_SCORE) return null
        if ((scored.getOrNull(1)?.second ?: 0f) >= best.second - MIN_MARGIN) return null
        return best
    }
}
