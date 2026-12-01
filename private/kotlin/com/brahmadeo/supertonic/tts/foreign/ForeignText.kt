package com.brahmadeo.supertonic.tts.foreign

import com.brahmadeo.supertonic.tts.utils.RussianNumberNormalizer

/** Expand Roman labels before deciding script boundaries; preserve other text and punctuation. */
internal object ForeignText {
    data class Part(val text: String, val foreign: Boolean)
    private val words = Regex("[\\p{L}\\p{M}\\p{N}]+(?:['’–-][\\p{L}\\p{M}\\p{N}]+)*")
    fun split(source: String): List<Part> {
        val text = com.brahmadeo.supertonic.tts.utils.RussianBookNormalizer.romanNumerals(source)
        val tokens = words.findAll(text).toList()
        val kinds = tokens.map { token -> when {
            token.value.any { it in 'Ѐ'..'ӿ' } -> false
            token.value.any { it.isLetter() } -> true
            else -> null
        } }
        var previous: Boolean? = null
        val resolved = kinds.mapIndexed { i, kind ->
            (kind ?: previous ?: kinds.drop(i + 1).firstOrNull { it != null } ?: false).also { previous = it }
        }
        if (tokens.isEmpty()) return listOf(Part(text, false))
        val result = mutableListOf<Part>(); var start = 0; var kind = resolved.first()
        tokens.forEachIndexed { i, token -> if (resolved[i] != kind) {
            result += Part(text.substring(start, token.range.first), kind)
            start = token.range.first; kind = resolved[i]
        } }
        result += Part(text.substring(start), kind)
        return result
    }
    /** Czech letters or common words; plain Latin otherwise reads as English (the old single-language default). */
    fun looksCzech(text: String): Boolean {
        val lower = text.lowercase()
        if (lower.any { it in "čďěňřšťůž" }) return true
        val hints = setOf("jsem", "jsou", "prosim", "dobry", "ahoj", "neni", "dobré", "děkuji", "dobrý", "máte", "nebo")
        return words.findAll(lower).any { it.value in hints }
    }
    fun prepareNumbers(text: String, normalizer: RussianNumberNormalizer): RussianNumberNormalizer.LlmNumbers {
        val output = StringBuilder(); val ranges = mutableListOf<IntRange>()
        split(text).forEach { part ->
            if (part.foreign) output.append(part.text) else {
                val prepared = normalizer.prepareForLlm(part.text); val offset = output.length
                output.append(prepared.text)
                prepared.ranges.forEach { ranges += (it.first + offset)..(it.last + offset) }
            }
        }
        return RussianNumberNormalizer.LlmNumbers(output.toString(), ranges)
    }
    fun transliterate(text: String): String {
        val from = "abcdefghijklmnopqrstuvwxyzáčďéěíňóřššťúůýž"
        val to = listOf("а","б","к","д","е","ф","г","х","и","дж","к","л","м","н","о","п","к","р","с","т","у","в","в","кс","и","з",
            "а","ч","д","е","е","и","н","о","рж","ш","ш","т","у","у","и","ж")
        return text.lowercase().map { ch -> from.indexOf(ch).let { if (it >= 0) to[it] else ch.toString() } }.joinToString("")
    }
}
