package com.brahmadeo.supertonic.tts.ruaccent

import com.brahmadeo.supertonic.tts.llm.StressCheck

/** Слова RUAccent 2 в исходном тексте, и спор с разметкой LLM: общие слова решает RUAccent 2, незнакомые ему имена — LLM. */
internal object AccentMerge {
    private val token = Regex("[+А-Яа-яЁё\u0301]+")

    fun render(text: String, words: List<AccentEngine.Word>, yo: Boolean): String {
        val out = StringBuilder(text.length + words.size); var p = 0
        for (w in words) {
            out.append(text, p, w.start).append(one(text, w, yo)); p = w.end
        }
        return out.append(text, p, text.length).toString()
    }

    private fun one(text: String, w: AccentEngine.Word, yo: Boolean): String {
        val written = text.substring(w.start, w.end)
        return if (w.source == AccentEngine.Source.KEPT) written else AccentEngine.render(written, w.out, yo)
    }

    fun finish(source: String, text: String, yo: Boolean, bookNames: Set<String>, words: (String) -> List<AccentEngine.Word>): String {
        val explicit = StressCheck.explicitOccurrences(source); val added = StressCheck.addedYo(source, text)
        val seen = HashMap<String, Int>()
        // Текст без знаков и ё, которых в книге не было; at[i] — место буквы i в тексте LLM.
        val plain = StringBuilder(text.length); val at = IntArray(text.length + 1); var p = 0
        for (m in token.findAll(text)) {
            while (p < m.range.first) { at[plain.length] = p; plain.append(text[p++]) }
            val bare = m.value.replace("\u0301", "").replace("+", "").lowercase()
            val n = seen[bare] ?: 0; seen[bare] = n + 1
            val keep = explicit[bare]?.contains(n) == true; val back = bare in added
            for (i in m.range) {
                val c = text[i]
                if (!keep && (c == '\u0301' || c == '+')) continue
                at[plain.length] = i
                plain.append(if (!keep && back && c == 'ё') 'е' else if (!keep && back && c == 'Ё') 'Е' else c)
            }
            p = m.range.last + 1
        }
        while (p < text.length) { at[plain.length] = p; plain.append(text[p++]) }
        at[plain.length] = text.length
        val s = plain.toString(); val out = StringBuilder(text.length + 16); var q = 0
        for (w in words(s)) {
            out.append(s, q, w.start); q = w.end
            val llm = text.substring(at[w.start], at[w.end]).trimEnd { !it.isLetter() && it != '\u0301' }
            val word = s.substring(w.start, w.end)
            val name = word[0].isUpperCase() && word.any { it.isLowerCase() } && w.source != AccentEngine.Source.KEPT
            val known = AccentText.key(word.replace("\u0301", "").replace("+", "")) in bookNames
            val marked = '\u0301' in llm || llm.any { it == 'ё' || it == 'Ё' }
            val newYo = llm.count { it == 'ё' || it == 'Ё' } > word.count { it == 'ё' || it == 'Ё' }
            val trust = name && marked && (known || (!w.first && (w.source == AccentEngine.Source.MODEL ||
                (newYo && w.source == AccentEngine.Source.DICTIONARY))))
            out.append(if (trust) llm else one(s, w, yo))
        }
        return out.append(s, q, s.length).toString()
    }
}
