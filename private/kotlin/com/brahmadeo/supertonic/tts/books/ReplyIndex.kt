package com.brahmadeo.supertonic.tts.books

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText

/** Who speaks each word of the dialogue paragraphs of a prepared book («Разметка реплик»), so any reader gets the
 * voices at once, without the LLM. Readers cut the text their own way — Moon+ by paragraph, Readest by sentence and
 * further at every inline tag of the book (a piece may start with «, »), without the leading dash — so the index is
 * by word: a word is found by its letters and the [WINDOW] − 1 words before it (across paragraphs, in reading order).
 * Punctuation never matters; a word whose key two places share with different voices is left out (its neighbours
 * decide). Stored compactly: sorted 8-byte keys + 2-byte voice numbers, base64 ("codes" lists the voices). */
class ReplyIndex private constructor(private val keys: BookIndexKeys, private val values: ShortArray, private val codes: List<Voice>) {
    data class Voice(val role: VoiceRole, val speaker: String?)

    val size get() = keys.size

    private val canonicalCodes = run {
        val firstCode = HashMap<Voice, Int>()
        IntArray(codes.size) { i -> firstCode.getOrPut(codes[i]) { i } }
    }

    private fun codeAt(index: Int): Int = if (index >= 0) canonicalCodes[values[index].toInt()] else -1

    /** Voice parts of [text] (they join back to [text] exactly) after the words [before] (the reader's previous text,
     * at most [WINDOW] − 1 kept), or null when no word of it is in the index. */
    fun resolve(text: String, before: List<String>, voice: (VoiceRole, String?) -> String?): List<VoiceRoleText>? {
        if (keys.isEmpty()) return null
        val units = unit.findAll(text).toList()
        val normalized = units.map { letters(it.value) }
        val words = normalized.indices.filter { normalized[it].isNotEmpty() }
        if (words.isEmpty()) return null
        val windows = WordWindows(words.map { normalized[it] }, before)
        val full = keys.lookup(windows.keys)
        val start = windows.words.take(WINDOW)
        val prefixes = keys.lookup(LongArray(minOf(words.size, WINDOW - 1)) { startKey(start, it) })
        val found = IntArray(words.size) { i ->
            val match = if (i >= windows.firstFull) codeAt(full[i - windows.firstFull]) else -1
            if (match >= 0) match else prefixes.getOrNull(i)?.let(::codeAt) ?: -1
        }
        val offsets = IntArray(words.size) { i ->
            // Attach the punctuation before a word to that word's voice.
            var u = words[i]
            while (u > 0 && normalized[u - 1].isEmpty()) u--
            units[u].range.first
        }
        val anchoredStart = prefixes.any { it >= 0 }
        val spans = NativeBookIndex.roles(found, offsets, anchoredStart) ?: roleSpans(found, offsets, anchoredStart)
        if (spans.isEmpty()) return null
        val parts = List(spans.size / 2) { i ->
            val at = i * 2
            val v = codes[spans[at + 1]]
            VoiceRoleText(text.substring(spans[at], spans.getOrElse(at + 2) { text.length }),
                v.role, v.speaker, voice(v.role, v.speaker))
        }
        return parts.takeIf { it.joinToString("") { p -> p.text } == text }
    }

    private fun roleSpans(matches: IntArray, offsets: IntArray, anchoredStart: Boolean): IntArray {
        var previous = matches.firstOrNull { it >= 0 } ?: return IntArray(0)
        // Do not paint a long unknown fragment from a single match in the reader's history.
        if (matches.size >= WINDOW * 2 && !anchoredStart &&
            (WINDOW - 1 until matches.size).count { matches[it] >= 0 } < 2) return IntArray(0)
        val spans = mutableListOf(0, previous)
        var lastCut = 0
        for (i in 1 until matches.size) {
            val next = matches[i]
            if (next >= 0 && next != previous) {
                val offset = offsets[i]
                if (offset > lastCut) {
                    spans += offset
                    spans += next
                    lastCut = offset
                }
                previous = next
            }
        }
        return spans.toIntArray()
    }

    companion object {
        const val ALGORITHM = "words4-fnv1a64"
        const val WINDOW = 4
        private const val SPACE = "\\s\\u00A0\\u2000-\\u200A\\u202F\\u205F\\u3000\\uFEFF"
        private val unit = Regex("[^$SPACE]+[$SPACE]*")
        private val dialogue = Regex("^[$SPACE]*[—–\\-]|[«„“\"]")

        /** Lowercase letters and digits of a word (ё → е, no stress marks). */
        fun letters(word: String) = BookFingerprint.letters(word)
        fun key(window: Collection<String>) = BookFingerprint.hashWords(window)
        /** Separate namespace for the first words of a paragraph: enough following words identify its beginning
         * when a reader starts here without the preceding paragraph. Ordinary word windows stay unchanged. */
        private fun startKey(words: List<String>, offset: Int) = BookFingerprint.hash("\u0001start$offset " + words.joinToString(" "))
        /** The words of [text] in reading order (for the window of the next text). */
        fun words(text: String): List<String> = unit.findAll(text).map { letters(it.value) }.filter { it.isNotEmpty() }.toList()
        /** A paragraph that may hold speech; the others are narration and are not in the index (the author reads them). */
        fun isDialogue(text: String) = dialogue.containsMatchIn(text)

        fun code(v: Voice) = (when (v.role) { VoiceRole.MALE -> "m"; VoiceRole.FEMALE -> "f"; else -> "a" }) + (v.speaker?.let { ":$it" } ?: "")
        fun voice(code: String): Voice? {
            val f = code.split(':')
            val role = when (f[0]) { "m" -> VoiceRole.MALE; "f" -> VoiceRole.FEMALE; "a" -> VoiceRole.AUTHOR; else -> return null }
            return Voice(role, f.getOrNull(1)?.ifBlank { null }?.takeIf { role != VoiceRole.AUTHOR })
        }

        /** Builder: feed every paragraph of the book in reading order; [plan] is the LLM's voices of a dialogue paragraph. */
        class Builder {
            private val window = ArrayDeque<String>()
            private val entries = HashMap<Long, Voice>()
            private val clash = HashSet<Long>()
            // Narration is not exported, but its windows still disqualify a matching character window. Otherwise
            // a common phrase such as «и вот ты уже» can colour an unrelated narration paragraph with one hit.
            private val narration = HashSet<Long>()
            val size get() = entries.size
            val clashes get() = clash.size
            fun add(paragraph: String, plan: List<VoiceRoleText>?) {
                val roles = plan?.let { parts ->
                    var end = 0
                    val ends = IntArray(parts.size)
                    for ((i, part) in parts.withIndex()) {
                        val count = part.text.length
                        if (!paragraph.regionMatches(end, part.text, 0, count)) return@let null
                        end += count
                        ends[i] = end
                    }
                    ends.takeIf { end == paragraph.length }
                }
                fun roleAt(offset: Int): VoiceRoleText? {
                    if (roles == null) return null
                    // Find the first span whose end is strictly after the word, including empty spans.
                    var lo = 0
                    var hi = roles.size
                    while (lo < hi) {
                        val mid = (lo + hi) ushr 1
                        if (roles[mid] <= offset) lo = mid + 1 else hi = mid
                    }
                    return plan.getOrNull(lo)
                }
                val prefix = ArrayDeque<String>()
                fun markNarration(k: Long) {
                    narration += k
                    if (entries[k]?.role?.let { it != VoiceRole.AUTHOR } == true) {
                        entries.remove(k); clash += k
                    }
                }
                fun putVoice(k: Long, v: Voice) {
                    if (k in narration && v.role != VoiceRole.AUTHOR) { entries.remove(k); clash += k }
                    if (k in clash) return
                    val old = entries.putIfAbsent(k, v)
                    if (old != null && old != v) { entries.remove(k); clash += k }
                }
                val startUnits = unit.findAll(paragraph).filter { letters(it.value).isNotEmpty() }.take(WINDOW).toList()
                val startWords = startUnits.map { letters(it.value) }
                for ((i, m) in startUnits.take(WINDOW - 1).withIndex()) {
                    val k = startKey(startWords, i)
                    val part = roleAt(m.range.first + m.value.indexOfFirst { it.isLetterOrDigit() })
                    if (part == null) markNarration(k)
                    else putVoice(k, Voice(part.role, part.character?.takeIf { part.role != VoiceRole.AUTHOR }))
                }
                for (m in unit.findAll(paragraph)) {
                    val w = letters(m.value); if (w.isEmpty()) continue
                    window.addLast(w); while (window.size > WINDOW) window.removeFirst()
                    // Начало абзаца: четырёх слов ещё нет, но реплика уже началась. Раньше такие слова молча
                    // выпадали, и первая реплика абзаца читалась голосом рассказчика.
                    if (window.isEmpty()) continue
                    val k = key(window)
                    if (roles == null) {
                        markNarration(k)
                        // A reader can start a paragraph without preceding words. Protect its short initial windows
                        // too, against the short keys at the beginning of a dialogue/book.
                        if (prefix.size < WINDOW - 1) { prefix.addLast(w); markNarration(key(prefix)) }
                        continue
                    }
                    val part = roleAt(m.range.first + m.value.indexOfFirst { it.isLetterOrDigit() }) ?: continue
                    val v = Voice(part.role, part.character?.takeIf { part.role != VoiceRole.AUTHOR })
                    putVoice(k, v)
                }
            }
            /** (codes, base64 index) for the package. */
            fun export(): Pair<List<String>, String> {
                val codes = entries.values.map(::code).distinct().sorted()
                val number = codes.withIndex().associate { it.value to it.index }
                val sorted = entries.entries.sortedBy { it.key }
                val bytes = java.nio.ByteBuffer.allocate(sorted.size * 10)
                for ((k, v) in sorted) { bytes.putLong(k); bytes.putShort(number.getValue(code(v)).toShort()) }
                return codes to java.util.Base64.getEncoder().encodeToString(bytes.array())
            }
        }

        fun parse(codes: List<String>, index: String): ReplyIndex {
            val voices = codes.map { requireNotNull(voice(it)) { "Некорректная разметка реплики" } }
            require(voices.size <= Short.MAX_VALUE) { "Слишком много голосов в разметке" }
            val bytes = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(index))
            require(bytes.remaining() % 10 == 0) { "Некорректная разметка реплик" }
            val n = bytes.remaining() / 10
            val keys = LongArray(n); val values = ShortArray(n)
            for (i in 0 until n) {
                keys[i] = bytes.long; values[i] = bytes.short
                require(values[i] in 0 until voices.size) { "Некорректная разметка реплик" }
                require(i == 0 || keys[i] > keys[i - 1]) { "Разметка реплик не упорядочена" }
            }
            return ReplyIndex(BookIndexKeys(keys), values, voices)
        }

        val EMPTY = ReplyIndex(BookIndexKeys(LongArray(0)), ShortArray(0), emptyList())
    }
}
