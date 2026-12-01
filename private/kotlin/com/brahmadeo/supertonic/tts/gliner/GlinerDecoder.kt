package com.brahmadeo.supertonic.tts.gliner

/**
 * Turns the raw outputs of the GLiNER2.5 graph into mentions.
 *
 * The graph scores a fixed number of candidate word spans per query; a candidate is a mention when it is valid and
 * its sigmoid passes the threshold. Overlaps are resolved with the "flat" policy declared by the model manifest: the
 * best score wins, anything overlapping it is dropped. Word indices are half-open, so the span text is built from the
 * words the tokenizer produced for that paragraph.
 *
 * The candidate count is taken from the arrays themselves, never assumed, so an export with a different number of
 * candidates still decodes correctly.
 */
object GlinerDecoder {
    const val THRESHOLD = 0.5f

    data class Mention(
        val field: Int,
        val wordStart: Int,
        val wordEnd: Int,
        val charStart: Int,
        val charEnd: Int,
        val score: Float,
        val text: String,
    )

    /**
     * @param pairIndices [queries][candidates * 2] word spans
     * @param pairLogits  [queries][candidates]
     * @param pairValid   [queries][candidates]
     */
    fun decode(
        pairIndices: Array<IntArray>,
        pairLogits: Array<FloatArray>,
        pairValid: Array<BooleanArray>,
        words: List<GlinerTokenizer.Word>,
        text: String,
        threshold: Float = THRESHOLD,
    ): List<Mention> {
        if (words.isEmpty()) return emptyList()
        val out = ArrayList<Mention>()
        for (q in pairLogits.indices) {
            val logits = pairLogits[q]
            val candidates = logits.size
            if (candidates == 0) continue
            val valid = pairValid.getOrNull(q)
            val spans = pairIndices.getOrNull(q)
            val free = FloatArray(candidates) { Float.NEGATIVE_INFINITY }
            val start = IntArray(candidates) { -1 }
            val end = IntArray(candidates) { -1 }
            for (i in 0 until candidates) {
                if (valid == null || !valid.getOrElse(i) { false }) continue
                val score = sigmoid(logits[i])
                if (score < threshold) continue
                val ws = spans?.getOrElse(i * 2) { -1 } ?: -1
                val we = spans?.getOrElse(i * 2 + 1) { -1 } ?: -1
                if (ws < 0 || we <= ws || we > words.size) continue
                free[i] = score
                start[i] = ws
                end[i] = we
            }
            out.addAll(flatten(free, start, end, candidates, words, text, q))
        }
        return out.sortedWith(
            compareBy<Mention> { it.charStart }
                .thenByDescending { it.score }
                .thenBy { it.field },
        )
    }

    /** Flat policy: keep the best span, drop everything that overlaps it, then continue with the next one. */
    private fun flatten(
        score: FloatArray,
        start: IntArray,
        end: IntArray,
        candidates: Int,
        words: List<GlinerTokenizer.Word>,
        text: String,
        field: Int,
    ): List<Mention> {
        val order = (0 until candidates).filter { start[it] >= 0 }
            .sortedWith(compareByDescending<Int> { score[it] }.thenBy { start[it] }.thenBy { end[it] })
        val kept = ArrayList<Mention>()
        for (i in order) {
            val overlaps = kept.any { m -> start[i] < m.wordEnd && m.wordStart < end[i] }
            if (overlaps) continue
            val cs = words[start[i]].start
            val ce = minOf(words[end[i] - 1].end, text.length)
            if (ce <= cs) continue
            kept.add(Mention(field, start[i], end[i], cs, ce, score[i], text.substring(cs, ce)))
        }
        return kept
    }

    private fun sigmoid(x: Float): Float = 1f / (1f + kotlin.math.exp(-x))
}
