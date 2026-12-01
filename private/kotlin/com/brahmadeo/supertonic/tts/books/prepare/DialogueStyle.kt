package com.brahmadeo.supertonic.tts.books.prepare

/** Как в этой книге оформлены реплики. Издания (и конвертеры) делают это по-разному: длинное тире «—»,
 * короткое «–», дефис с пробелом «- Да, - сказал он», кавычки «Да», сказал он. Стиль определяется один раз
 * по всей книге перед разметкой; правила, ищущие ремарку («сказал Иван»), читают абзац в этом стиле. */
data class DialogueStyle(val kind: Kind, val dash: Char?, val dashLines: Int, val quoteLines: Int) {
    enum class Kind { DASH, QUOTES, NONE }

    /** Для журнала подготовки. */
    fun describe(): String = when (kind) {
        Kind.DASH -> "тире «$dash» ($dashLines реплик)"
        Kind.QUOTES -> "кавычки ($quoteLines реплик)"
        Kind.NONE -> "не определено (тире $dashLines, кавычки $quoteLines)"
    }

    companion object {
        val DASH = DialogueStyle(Kind.DASH, '—', 0, 0)
        private const val MIN_LINES = 5
        private val DASH_LEAD = Regex("^[\\s\\p{Z}]*(--?|[‐‑‒–—―−])[\\s\\p{Z}]")
        private val QUOTE_LEAD = Regex("^[\\s\\p{Z}]*[«„“\"]")

        fun detect(texts: List<String>): DialogueStyle {
            val dashes = HashMap<Char, Int>()
            var quotes = 0
            for (t in texts) {
                DASH_LEAD.find(t)?.let { m -> val c = m.groupValues[1].first(); dashes[c] = (dashes[c] ?: 0) + 1 }
                    ?: run { if (QUOTE_LEAD.containsMatchIn(t) && t.length > 3) quotes++ }
            }
            val dashLines = dashes.values.sum()
            val main = dashes.maxByOrNull { it.value }?.key
            return when {
                quotes >= MIN_LINES && quotes > dashLines * 2 -> DialogueStyle(Kind.QUOTES, main, dashLines, quotes)
                dashLines >= MIN_LINES -> DialogueStyle(Kind.DASH, main, dashLines, quotes)
                else -> DialogueStyle(Kind.NONE, main, dashLines, quotes)
            }
        }
    }
}
