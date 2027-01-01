package com.brahmadeo.supertonic.tts.cards

/** Текст открытки: абзацы для озвучки, части для запроса оформления и место цитаты внутри произнесённой фразы. */
object CardText {
    const val MAX_CHARS = 60_000
    private const val PARAGRAPH = 1200
    private val sentenceEnd = Regex("(?<=[.!?…][»”\"]?)\\s+")

    /** Без разметки, которую любит модель: звёздочки, решётки, пустые строки. */
    fun paragraphs(text: String): List<String> = text.replace("\r", "").split('\n')
        .map { it.replace(Regex("^\\s*#{1,6}\\s+"), "").replace("**", "").replace("__", "").replace(Regex("[\\s\\u00A0]+"), " ").trim() }
        .filter { p -> p.any { it.isLetterOrDigit() } }
        .flatMap { p ->
            if (p.length <= PARAGRAPH) listOf(p) else {
                val out = ArrayList<String>(); val b = StringBuilder()
                for (s in p.split(sentenceEnd).flatMap { it.chunked(PARAGRAPH) }) {
                    if (b.isNotEmpty() && b.length + s.length + 1 > PARAGRAPH) { out += b.toString(); b.clear() }
                    if (b.isNotEmpty()) b.append(' ')
                    b.append(s)
                }
                out + b.toString()
            }
        }

    /** Соседние абзацы одним запросом: номера абзацев до [limit] знаков. */
    fun batches(paragraphs: List<String>, limit: Int = 7000): List<IntRange> {
        val out = ArrayList<IntRange>(); var from = 0; var size = 0
        for (i in paragraphs.indices) {
            if (i > from && size + paragraphs[i].length > limit) { out += from until i; from = i; size = 0 }
            size += paragraphs[i].length
        }
        if (from < paragraphs.size) out += from..paragraphs.lastIndex
        return out
    }

    /** Freesound отдаёт лицензию ссылкой; получателю понятнее имя. */
    fun license(value: String): String = Regex("creativecommons\\.org/licenses/([a-z-]+)/([0-9.]+)").find(value)?.let { "CC ${it.groupValues[1].uppercase()} ${it.groupValues[2]}" }
        ?: if ("publicdomain/zero" in value) "CC0" else value

    private val word = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}\\u0301]*")
    /** Где в [line] кончается предложение с цитатой [quote] (её последние слова); null — такой цитаты нет или она не одна. */
    fun sentenceEnd(line: String, quote: String): Int? {
        val q = words(quote).takeLast(4); if (q.isEmpty()) return null
        val found = word.findAll(line).toList(); val w = found.map { norm(it.value) }
        val at = (0..w.size - q.size).filter { i -> q.indices.all { w[i + it] == q[it] } }.singleOrNull() ?: return null
        val from = found[at + q.size - 1].range.last + 1
        var end = from
        while (end < line.length && line[end] !in ".!?…") end++
        while (end < line.length && line[end] in ".!?…»”\")") end++
        return end
    }

    /** Начало предложения, которое открывает цитата [quote]. */
    fun sentenceStart(line: String, quote: String): Int? {
        val q = words(quote).take(4); if (q.isEmpty()) return null
        val found = word.findAll(line).toList(); val w = found.map { norm(it.value) }
        val at = (0..w.size - q.size).filter { i -> q.indices.all { w[i + it] == q[it] } }.singleOrNull() ?: return null
        var start = found[at].range.first
        while (start > 0 && line[start - 1] !in ".!?…\n") start--
        while (start < line.length && line[start] in " »”\")") start++
        return start
    }

    private fun norm(s: String) = s.replace("\u0301", "").lowercase().replace('ё', 'е')
    fun words(text: String): List<String> = word.findAll(text).map { norm(it.value) }.toList()

    /** Доля фразы [spoken] (0..1), на которой начинается [quote]; null — цитаты здесь нет или она не единственная. */
    fun position(spoken: String, quote: String): Float? {
        val q = words(quote)
        if (q.isEmpty()) return null
        val found = word.findAll(spoken).toList()
        val w = found.map { norm(it.value) }
        // Начало цитаты решает место: конец может прийтись на следующую фразу или прочитанное словами число.
        val part = q.take(3)
        if (part.sumOf { it.length } < 4) return null
        val at = (0..w.size - part.size).filter { i -> part.indices.all { w[i + it] == part[it] } }.singleOrNull() ?: return null
        return found[at].range.first.toFloat() / spoken.length
    }
}
