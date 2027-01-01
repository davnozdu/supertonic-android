package com.brahmadeo.supertonic.tts.tera

import kotlin.math.abs

/** Audible punctuation boundaries, independent of whether LLM preparation is enabled. */
object TeraPunctuationPauses {
    data class Part(val text: String, val pauseMs: Int)
    private val abbreviations = setOf("г", "гг", "ул", "д", "кв", "стр", "им", "рис", "см", "напр", "др", "руб", "коп", "тыс", "млн", "млрд", "т", "е", "н", "п")
    private fun abbreviationDot(text: String, index: Int): Boolean {
        var next = index + 1
        while (next < text.length && text[next].isWhitespace()) next++
        if (next == text.length) return false // Retain the breath at a paragraph end.
        var start = index
        while (start > 0 && text[start - 1].isLetter()) start--
        val token = text.substring(start, index)
        val lower = token.lowercase()
        if (lower in abbreviations && text[next].isUpperCase() && lower !in setOf("г", "гг", "ул", "им", "рис", "см")) return false
        return lower in abbreviations ||
            (token.length == 1 && token[0].isUpperCase() && text[next].isUpperCase())
    }

    /** Pause owed at the end of [text] for every model: an ellipsis trails off a little longer than a period. */
    fun endPauseMs(text: String, sentenceMs: Int): Int {
        val t = text.trimEnd('"', '\'', '»', '”', ')', ']', ' ')
        return if (t.endsWith('…') || t.endsWith("...")) sentenceMs * 13 / 10 else sentenceMs
    }

    fun split(text: String, commaMs: Int = 180, sentenceMs: Int = 420, sentenceOnly: Boolean = false): List<Part> {
        val result = mutableListOf<Part>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val numeric = i > 0 && i + 1 < text.length && text[i - 1].isDigit() && text[i + 1].isDigit()
            val pause = when {
                sentenceOnly && c !in ".!?…" -> 0
                numeric -> 0
                c == ',' -> commaMs
                c in ";:" -> commaMs + 80
                (c in "—–" || (c == '-' && i > 0 && i + 1 < text.length && text[i - 1].isWhitespace() && text[i + 1].isWhitespace())) &&
                    text.substring(start, i).any { it.isLetterOrDigit() } -> commaMs + 40
                c in ".!?…" -> {
                    // Keep dots inside abbreviations and dates intact.
                    if (c == '.' && ((i + 1 < text.length && text[i + 1].isLetterOrDigit()) || abbreviationDot(text, i))) 0
                    // An ellipsis trails off: a little longer than a period, as in reading aloud (TeraTTS fork: 0.65 vs 0.5 s).
                    else if (c == '…' || text.startsWith("...", i)) sentenceMs * 13 / 10
                    else sentenceMs
                }
                else -> 0
            }
            if (pause > 0) {
                var end = i + 1
                while (end < text.length && text[end] in ".!?…\"'«»“”„)]") end++
                val part = text.substring(start, end).trim()
                if (part.any { it.isLetterOrDigit() }) result += Part(part, pause)
                else if (result.isNotEmpty()) {
                    val previous = result.removeAt(result.lastIndex)
                    result += Part(previous.text + part, maxOf(previous.pauseMs, pause))
                }
                start = end
                i = end
            } else i++
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) result += Part(tail, 0)
        return result
    }

    fun synthesisParts(parts: List<Part>): List<Part> {
        // The released duration predictor has an approximately one-second
        // floor for isolated Russian interjections, including three-syllable
        // replies such as "Хорошо," and "Понятно,". Give those replies adjacent
        // context too; keep their punctuation and never trim generated speech.
        // A standalone reply has no neighbouring text and stays intact.
        fun short(part: Part) = part.text.count { it.lowercaseChar() in "аеёиоуыэюя" } <= 3 &&
            part.text.count { it.isLetter() } <= 12
        val result = mutableListOf<Part>()
        var pending: Part? = null
        for (part in parts) {
            val combined = pending?.let { Part(it.text + " " + part.text, part.pauseMs) } ?: part
            pending = null
            if (short(combined)) pending = combined else result += combined
        }
        pending?.let { tail ->
            if (result.isEmpty()) result += tail
            else {
                val previous = result.removeAt(result.lastIndex)
                result += Part(previous.text + " " + tail.text, tail.pauseMs)
            }
        }
        return result
    }

    /** Add only the missing silence; retain natural model pauses already present. */
    fun missingSilenceSamples(pcm: ByteArray, pauseMs: Int, sampleRate: Int = 44100): Int {
        val needed = sampleRate.toLong() * pauseMs / 1000
        if (needed <= 0) return 0
        // Most fragments end with very few quiet samples. Cross JNI only when the tail is long.
        var silentSamples = 0
        var offset = pcm.size - 2
        while (offset >= 0 && silentSamples < needed) {
            val sample = ((pcm[offset].toInt() and 255) or (pcm[offset + 1].toInt() shl 8)).toShort().toInt()
            if (abs(sample) > 160) break
            silentSamples++
            offset -= 2
            if (silentSamples == 256 && offset >= 0 && needed > silentSamples) {
                val limit = minOf(needed, pcm.size.toLong() / 2).toInt()
                com.brahmadeo.supertonic.tts.utils.NativeAudioDsp.trailingSilence(pcm, limit)?.let {
                    return (needed - it).coerceAtLeast(0).toInt()
                }
            }
        }
        return (needed - silentSamples).coerceAtLeast(0).toInt()
    }
}
