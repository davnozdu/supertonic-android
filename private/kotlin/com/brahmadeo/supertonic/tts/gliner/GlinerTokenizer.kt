package com.brahmadeo.supertonic.tts.gliner

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Tokenizer of GLiNER2.5: a Unigram model with Metaspace pre-tokenization, ported from tokenizer.json so that the
 * phone tokenizes exactly like the Python package.
 *
 * Differences from a naive port, all of them deliberate:
 *  - the vocabulary is read from a compact binary (length-prefixed UTF-8 piece plus a float score), because the
 *    16 MB tokenizer.json is not worth keeping in an APK;
 *  - the added tokens ([P], [E], [SEP_TEXT], …) are cut out first, like HuggingFace does, and only the text between
 *    them goes through the Unigram Viterbi;
 *  - words can be encoded on their own ([encodeWords]), which is what lets a long paragraph be split into chunks
 *    without re-splitting the text and losing character offsets;
 *  - every prompt is capped at [MAX_TOKENS], because the encoder behind the export is a 512-position model.
 */
class GlinerTokenizer private constructor(
    private val ids: HashMap<String, Int>,
    private val scores: FloatArray,
    private val added: List<Pair<String, Int>>,
    /** Content to id of the special tokens, so callers can find markers inside an encoded prompt. */
    val addedIds: Map<String, Int>,
    val unkId: Int,
    private val unkVocabScore: Float,
) {
    private val unkPenalty = unkVocabScore - 10f
    private val maxPiece = ids.keys.maxOfOrNull { it.length } ?: 1

    fun encode(text: String, lower: Boolean = true): IntArray {
        val out = ArrayList<Int>(text.length / 3 + 8)
        var i = 0
        while (i < text.length) {
            val hit = addedAt(text, i)
            if (hit != null) {
                out.add(hit.second)
                i = hit.first
                continue
            }
            var j = i
            while (j < text.length && addedAt(text, j) == null) j++
            out.addAll(unigram(text.substring(i, j), lower))
            i = j
        }
        return out.toIntArray()
    }

    private fun addedAt(text: String, at: Int): Pair<Int, Int>? {
        for ((piece, id) in added) {
            if (text.startsWith(piece, at)) return (at + piece.length) to id
        }
        return null
    }

    /** Metaspace + Unigram Viterbi: every whitespace-separated chunk is prefixed with the ▁ marker. */
    private fun unigram(segment: String, lower: Boolean): List<Int> {
        if (segment.isBlank()) return emptyList()
        val out = ArrayList<Int>(segment.length / 3 + 4)
        var at = 0
        while (at < segment.length) {
            while (at < segment.length && segment[at].isWhitespace()) at++
            if (at >= segment.length) break
            var end = at
            while (end < segment.length && !segment[end].isWhitespace()) end++
            val word = segment.substring(at, end)
            val marked = if (word.startsWith('▁')) word else "▁$word"
            out.addAll(viterbi(if (lower) marked.lowercase() else marked))
            at = end
        }
        return out
    }

    private fun viterbi(piece: String): List<Int> {
        val n = piece.length
        if (n == 0) return emptyList()
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val back = IntArray(n + 1)
        best[0] = 0f
        for (start in 0 until n) {
            if (best[start] == Float.NEGATIVE_INFINITY) continue
            val limit = minOf(n, start + maxPiece)
            for (end in start + 1..limit) {
                val candidate = ids[piece.substring(start, end)] ?: continue
                val score = best[start] + scores[candidate]
                if (score > best[end]) {
                    best[end] = score
                    back[end] = candidate
                }
            }
            // unknown single character: the model never trained on it, so it costs the unknown penalty
            if (best[start + 1] == Float.NEGATIVE_INFINITY) {
                best[start + 1] = best[start] + unkPenalty
                back[start + 1] = unkId
            }
        }
        if (best[n] == Float.NEGATIVE_INFINITY) return listOf(unkId)
        val path = ArrayList<Int>()
        var at = n
        while (at > 0) {
            val id = back[at]
            path.add(id)
            at -= if (id == unkId) 1 else lengthOf(id)
        }
        return path.reversed()
    }

    private val lengths: Map<Int, Int> by lazy { ids.entries.associate { it.value to it.key.length } }

    private fun lengthOf(id: Int) = lengths[id] ?: 1

    /**
     * Word splitter of the reference implementation: URLs, e-mails and handles stay whole, everything else is a word
     * or a single symbol one at a time. Offsets are character offsets into the given text.
     */
    fun splitWords(text: String, lower: Boolean = true): List<Word> {
        val out = ArrayList<Word>()
        for (m in WORD_RE.findAll(text)) {
            val raw = m.value
            out.add(Word(if (lower) raw.lowercase() else raw, m.range.first, m.range.last + 1))
        }
        return out
    }

    /** The reference appends a final period when it is missing, and both the encoder and the decoder must agree on it. */
    fun wordsFor(text: String): List<Word> {
        val normalized = when {
            text.isEmpty() -> "."
            text.endsWith(".") || text.endsWith("!") || text.endsWith("?") -> text
            else -> "$text."
        }
        return splitWords(normalized)
    }

    /** Encodes just these words, with the entity prompt in front; returns how many of them fit into the model window. */
    fun encodeWords(labels: List<String>, words: List<Word>, maxTokens: Int = MAX_TOKENS,
                    /** Варианты классификации всего куска (тип места); пусто — без классификации. Тот же формат, что у
                     * библиотеки GLiNER2: «… ) ) [SEP_STRUCT] ( [P] task ( [L] a [L] b ) ) [SEP_TEXT]». */
                    classes: List<String> = emptyList(), task: String = "место"): Prompt {
        val prefix = buildString {
            append("( [P] entities ( ")
            for (label in labels) append("[E] ").append(label).append(' ')
            append(") ) ")
            if (classes.isNotEmpty()) {
                append("[SEP_STRUCT] ( [P] ").append(task).append(" ( ")
                for (c in classes) append("[L] ").append(c).append(' ')
                append(") ) ")
            }
            append("[SEP_TEXT] ")
        }
        val prefixIds = encode(prefix, lower = false)
        // the [E] markers are what the model reads as the query description; their positions are the query markers
        val marker = addedIds["[E]"] ?: -1
        val markers = ArrayList<Int>(labels.size)
        for ((i, id) in prefixIds.withIndex()) if (id == marker) markers.add(i)
        val clsMarker = addedIds["[L]"] ?: -1
        val clsMarkers = ArrayList<Int>(classes.size)
        if (classes.isNotEmpty()) for ((i, id) in prefixIds.withIndex()) if (id == clsMarker) clsMarkers.add(i)
        val ids = ArrayList<Int>(prefixIds.size + words.size * 3)
        prefixIds.forEach { ids.add(it) }
        val starts = ArrayList<Int>(words.size)
        var truncated = false
        for ((i, w) in words.withIndex()) {
            val piece = viterbi("▁" + w.text)
            if (ids.size + piece.size > maxTokens) {
                truncated = true
                break
            }
            starts.add(ids.size)
            ids.addAll(piece)
        }
        return Prompt(ids.toIntArray(), starts.toIntArray(), markers.toIntArray(), words.take(starts.size), truncated, clsMarkers.toIntArray())
    }

    data class Word(val text: String, val start: Int, val end: Int)

    data class Prompt(
        val ids: IntArray,
        val wordTokenStart: IntArray,
        val queryMarkers: IntArray,
        val words: List<Word>,
        val truncated: Boolean,
        /** Позиции маркеров [L] вариантов классификации (пусто — без неё). */
        val clsMarkers: IntArray = IntArray(0),
    )

    companion object {
        /** Positions of the encoder behind the export. */
        const val MAX_TOKENS = 510

        /** Word splitter of the reference implementation; Android rejects the (?U) flag, so letter classes are spelled out. */
        private val WORD_RE = Regex(
            """(?:https?://\S+|www\.\S+)""" +
                """|[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}""" +
                """|@[a-z0-9_]+""" +
                """|[\p{L}\p{N}_\p{M}\u200c\u200d]+(?:[-_][\p{L}\p{N}_\p{M}\u200c\u200d]+)*""" +
                """|\S""",
            setOf(RegexOption.IGNORE_CASE),
        )

        /**
         * Reads vocab.bin (int32 count, then length-prefixed UTF-8 piece + float32 score) and the added tokens.
         * The unknown id comes from the tokenizer metadata when it is present, otherwise it is the usual 3.
         */
        fun load(vocabBin: File, addedJson: File): GlinerTokenizer {
            val bytes = vocabBin.readBytes()
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val count = buf.int
            require(count in 1..4_000_000) { "vocab.bin: подозрительное число токенов $count" }
            val ids = HashMap<String, Int>(count * 2)
            val scores = FloatArray(count)
            for (i in 0 until count) {
                val len = buf.short.toInt() and 0xFFFF
                val raw = ByteArray(len)
                buf.get(raw)
                ids[String(raw, Charsets.UTF_8)] = i
                scores[i] = buf.float
            }
            val text = addedJson.readText().trim()
            val added = ArrayList<Pair<String, Int>>()
            // the file is either a bare [{id, content}] array or an object with an added_tokens array
            val array = if (text.startsWith("[")) org.json.JSONArray(text) else {
                val json = JSONObject(text)
                json.optJSONArray("added_tokens") ?: json.optJSONArray("added")
            }
            if (array != null) {
                for (k in 0 until array.length()) {
                    val item = array.optJSONObject(k) ?: continue
                    val content = item.optString("content")
                    val id = item.optInt("id", -1)
                    if (content.isNotEmpty() && id >= 0) added.add(content to id)
                }
            }
            added.sortByDescending { it.first.length }
            val unk = added.firstOrNull { it.first == "[UNK]" }?.second ?: DEFAULT_UNK
            return GlinerTokenizer(ids, scores, added, added.associate { it.first to it.second }, unk, scores[unk])
        }

        private const val DEFAULT_UNK = 3
    }
}
