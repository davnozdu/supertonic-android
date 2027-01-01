package com.brahmadeo.supertonic.tts.llm

/** A sentence of a reader that hands over one sentence at a time (KOReader) found in a paragraph prepared ahead by the
 * LLM: the same words, now with stress marks, ё, punctuation and numbers spelled out. The LLM keeps the words, so the
 * paragraph's words and the prepared words are matched (longest common subsequence of bare words) and the sentence is cut
 * out of the prepared text between its first and last matched word, with the punctuation that belongs to it. Pure. */
object SentenceAlign {
    private val word = Regex("[\\p{L}\\p{N}\\u0301]+")

    private val sentenceEnd = Regex("""[.!?…][»”"'’)]*(?:\s|$)""")
    private const val MAX_CELLS = 16_000_000L

    private fun alignment(source: List<String>, target: List<String>): IntArray {
        if (source == target) return IntArray(source.size) { it }
        val cells = source.size.toLong() * target.size
        if (cells == 0L || cells > MAX_CELLS) return IntArray(source.size) { -1 }
        val ids = HashMap<String, Int>()
        val left = IntArray(source.size) { ids.getOrPut(source[it]) { ids.size } }
        val right = IntArray(target.size) { ids.getOrPut(target[it]) { ids.size } }
        return NativeSentenceAlignment.align(left, right) ?: alignKotlin(left, right)
    }

    internal fun alignKotlin(left: IntArray, right: IntArray): IntArray {
        val width = right.size
        val down = ByteArray((left.size * width + 7) / 8)
        val row = IntArray(width + 1)
        for (i in left.lastIndex downTo 0) {
            var diagonal = 0
            for (j in right.lastIndex downTo 0) {
                val below = row[j]
                if (left[i] == right[j]) row[j] = diagonal + 1
                else if (below >= row[j + 1]) {
                    val cell = i * width + j
                    down[cell / 8] = (down[cell / 8].toInt() or (1 shl (cell % 8))).toByte()
                } else row[j] = row[j + 1]
                diagonal = below
            }
        }
        val map = IntArray(left.size) { -1 }
        var i = 0
        var j = 0
        while (i < left.size && j < width) {
            val cell = i * width + j
            if (left[i] == right[j]) map[i++] = j++
            else if ((down[cell / 8].toInt() and (1 shl (cell % 8))) != 0) i++
            else j++
        }
        return map
    }

    /** A word of a text: its bare form and where it is. */
    data class Token(val bare: String, val start: Int, val end: Int)

    fun tokens(text: String): List<Token> = word.findAll(text).map {
        Token(it.value.replace("́", "").lowercase().replace('ё', 'е'), it.range.first, it.range.last + 1)
    }.toList()

    /** The original paragraph aligned to its prepared form once; [cut] finds sentences in it. */
    class Aligned(val original: String, val prepared: String) {
        val source = tokens(original)
        private val target = tokens(prepared)
        /** For each original word, the prepared word it matched, or -1. */
        private val map = alignment(source.map { it.bare }, target.map { it.bare })
        val matchedShare = if (source.isEmpty()) 0.0 else map.count { it >= 0 }.toDouble() / source.size

        /** The prepared form of a sentence, when its place in this paragraph is unambiguous. */
        fun cut(sentence: String): Cut? = cut(sentence, tokens(sentence).map { it.bare })

        internal fun cut(sentence: String, words: List<String>): Cut? {
            if (words.isEmpty() || words.size > source.size) return null
            var only = -1
            var exact = -1
            val trimmed = sentence.trim()
            for (s in 0..source.size - words.size) {
                if (!words.indices.all { source[s + it].bare == words[it] }) continue
                only = if (only == -1) s else -2
                val start = source[s].start
                val end = source[s + words.lastIndex].end
                val endWithPunctuation = (end until original.length).firstOrNull { original[it].isWhitespace() } ?: original.length
                if (trimmed.contains(original.substring(start, endWithPunctuation))) {
                    exact = if (exact == -1) s else -2
                }
            }
            val at = (if (exact >= 0) exact else only).takeIf { it >= 0 } ?: return null
            val last = at + words.size - 1
            val inside = (at..last).filter { map[it] >= 0 }
            // Numbers spelled out (one word → several) leave some words unmatched; most must match.
            if (inside.size * 10 < words.size * 7) return null
            val prevSource = (at - 1 downTo 0).firstOrNull { map[it] >= 0 }
            val nextSource = (last + 1 until source.size).firstOrNull { map[it] >= 0 }
            val prevMatch = prevSource?.let { map[it] } ?: -1
            val nextMatch = nextSource?.let { map[it] } ?: target.size
            var first = prevMatch + 1
            var final = nextMatch - 1
            // A rewritten number can occupy the gap between two sentences. Use the same
            // punctuation boundary for both cuts so the gap cannot be spoken twice.
            if (prevSource != null && (first < map[inside.first()] || prevSource < at - 1)) {
                first = boundary(prevSource, at, prevMatch, map[inside.first()]) ?: return null
            }
            if (nextSource != null && (final > map[inside.last()] || nextSource > last + 1)) {
                final = (boundary(last, nextSource, map[inside.last()], nextMatch) ?: return null) - 1
            }
            // Leading punctuation of its own («— », «») after the previous sentence's closing marks; trailing up to
            // the space that ends it.
            val before = if (first == 0) prepared.substring(0, target[first].start)
                else prepared.substring(target[first - 1].end, target[first].start)
            val lead = if (first == 0) before else before.indexOfFirst { it.isWhitespace() }.let { if (it < 0) "" else before.substring(it) }
            val after = if (final + 1 >= target.size) prepared.substring(target[final].end)
                else prepared.substring(target[final].end, target[final + 1].start)
            val trail = after.indexOfFirst { it.isWhitespace() }.let { if (it < 0) after else after.substring(0, it) }
            val start = target[first].start - lead.trimStart().length
            val end = target[final].end + trail.length
            return Cut(start, end, prepared.substring(start, end).trim())
        }

        private fun boundary(left: Int, right: Int, from: Int, to: Int): Int? {
            if (!sentenceEnd.containsMatchIn(original.substring(source[left].end, source[right].start))) return null
            return (from until to).filter { i ->
                sentenceEnd.containsMatchIn(prepared.substring(target[i].end, target[i + 1].start))
            }.singleOrNull()?.plus(1)
        }
    }

    data class Cut(val start: Int, val end: Int, val text: String)

    /** The voice parts of a cut: the paragraph's plan (its texts concatenate to the prepared paragraph) clipped to it.
     * Empty when the plan does not cover the paragraph (then the sentence is read without roles). */
    fun clipPlan(prepared: String, plan: List<VoiceRoleText>, cut: Cut): List<VoiceRoleText> {
        if (plan.isEmpty() || plan.joinToString("") { it.text } != prepared) return emptyList()
        val out = mutableListOf<VoiceRoleText>()
        var at = 0
        for (part in plan) {
            val s = maxOf(at, cut.start); val e = minOf(at + part.text.length, cut.end)
            if (s < e) prepared.substring(s, e).takeIf { it.isNotBlank() }?.let { out += part.copy(text = it) }
            at += part.text.length
        }
        // Trimmed like the cut's text, so the parts and the text are the same characters.
        if (out.isNotEmpty()) {
            out[0] = out[0].copy(text = out[0].text.trimStart())
            out[out.lastIndex] = out[out.lastIndex].copy(text = out[out.lastIndex].text.trimEnd())
        }
        return out.filter { it.text.isNotEmpty() }
    }
}
