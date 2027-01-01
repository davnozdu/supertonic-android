package com.brahmadeo.supertonic.tts.utils

import android.content.Context

/**
 * Явные ошибки в словах книги исправляются до LLM и словарей (перенесено из форка TeraTTS 1.66–1.67, GPL-3.0,
 * github.com/9208499-ship-it/teratts-android, WordFixer). Список верных слов — полный словарь ударений
 * ([com.brahmadeo.supertonic.tts.llm.StressJudgeDictionary], 3,26 млн форм); пока его нет, текст не меняется.
 *
 *  1. Разорванный переносом: «хлес- тнут», «хлес-тнут» → «хлестнут» — только если склеенное есть в словаре, а часть
 *     нет («кто-то», «юго- и северо-» остаются).
 *  2. Цифры вместо букв после сканирования: «3десь» → «здесь», «0н» → «он», «6ыл» → «был» — только если выходит слово.
 *  3. Опечатка в одну букву: слово строчными, от пяти букв и двух слогов, которого нет в словаре, и ровно одно слово
 *     словаря на расстоянии одной буквы. С заглавной (вероятно, имя), односложные, слова личного словаря не трогаются.
 *
 * У каждого вида свой переключатель (все включены). Один и тот же текст всегда даёт один результат.
 */
object WordFixer {
    data class Fix(val from: String, val to: String)

    private const val ALPHABET = "абвгдежзийклмнопрстуфхцчшщъыьэюя"
    private val CYR = Regex("[А-Яа-яЁё]")
    private val HYPHEN_BREAK = Regex("""([А-Яа-яЁё]+)-([ \t]+|[ \t]*\n[ \t]*)?([а-яё]+)""")
    private val WITH_DIGITS = Regex("""(?<![\p{L}\d])[А-Яа-яЁё0-9]*[0-9][А-Яа-яЁё0-9]*(?![\p{L}\d])""")
    private val LOWER_WORD = Regex("""(?<![\p{L}\d\-])[а-яё]{5,}(?![\p{L}\d\-])""")
    private const val VOWELS = "аеёиоуыэюя"
    private val DIGIT_LETTER = mapOf('0' to 'о', '3' to 'з', '6' to 'б', '4' to 'ч')

    /** The text with the obvious mistakes put right; [isWord] answers for a word in small letters. */
    fun fix(text: String, isWord: (String) -> Boolean, typos: Boolean,
            keep: Set<String> = emptySet(), fixes: MutableList<Fix>? = null,
            hyphens: Boolean = true, digits: Boolean = true): String {
        if (!CYR.containsMatchIn(text)) return text
        fun known(w: String): Boolean { val l = w.lowercase(); return isWord(l) || isWord(l.replace('ё', 'е')) }

        // 1. hyphen breaks
        var t = if (!hyphens) text else HYPHEN_BREAK.replace(text) { m ->
            val a = m.groupValues[1]; val gap = m.groupValues[2]; val b = m.groupValues[3]
            val joined = a + b
            val ok = known(joined) && (!known(a) || !known(b)) && (gap.isNotEmpty() || !known("$a-$b")) &&
                a.lowercase() !in keep && b.lowercase() !in keep
            if (ok) { fixes?.add(Fix(m.value, joined)); joined } else m.value
        }

        // 2. digits for letters
        val src = t
        if (digits) t = WITH_DIGITS.replace(t) { m ->
            val w = m.value
            if (!CYR.containsMatchIn(w) || w.lowercase() in keep) return@replace w
            val caps = w.filter { it.isLetter() }.all { it.isUpperCase() } && w.count { it.isLetter() } > 1
            var c = buildString { for (ch in w) append(DIGIT_LETTER[ch]?.let { if (caps) it.uppercaseChar() else it } ?: ch) }
            // «3десь» opening a sentence: «Здесь»
            if (w[0].isDigit() && sentenceStart(src, m.range.first)) c = c.replaceFirstChar { it.uppercaseChar() }
            if (c.none { it.isDigit() } && known(c)) { fixes?.add(Fix(w, c)); c } else w
        }

        // 3. one-letter typos
        if (typos) {
            val memo = HashMap<String, String>()
            t = LOWER_WORD.replace(t) { m ->
                val w = m.value
                if (w in keep) return@replace w
                memo.getOrPut(w) {
                    // one syllable: the dictionary has no such words at all, so «not in it» says nothing —
                    // «вновь» was «put right» to «внове» (tolyos)
                    if (known(w) || w.count { it in VOWELS } <= 1) w else {
                        val found = HashSet<String>()
                        for (c in edits1(w)) if (c != w && known(c)) { found.add(c.replace('ё', 'е')); if (found.size > 1) break }
                        // ё / е are one word: the dictionary's spelling of it, if it has one
                        if (found.size == 1) {
                            val one = found.first()
                            edits1(w).firstOrNull { it.replace('ё', 'е') == one && isWord(it) } ?: one
                        } else w
                    }
                }.also { if (it != w) fixes?.add(Fix(w, it)) }
            }
        }
        return t
    }

    /** Does a sentence begin at [at] in [text] (only spaces, quotes, dashes, brackets after . ! ? … or the start)? */
    private fun sentenceStart(text: String, at: Int): Boolean {
        var i = at - 1
        while (i >= 0) {
            val c = text[i]
            if (c == '\n' || c == '.' || c == '!' || c == '?' || c == '…') return true
            if (!(c.isWhitespace() || c in "«»\"„“”'(-—–")) return false
            i--
        }
        return true
    }

    /** Every word one letter away from [w] (missed, one too many, two swapped, a wrong one). */
    private fun edits1(w: String): Sequence<String> = sequence {
        for (i in w.indices) yield(w.removeRange(i, i + 1))
        for (i in 0 until w.length - 1) yield(w.substring(0, i) + w[i + 1] + w[i] + w.substring(i + 2))
        for (i in w.indices) for (a in ALPHABET) if (a != w[i]) yield(w.substring(0, i) + a + w.substring(i + 1))
        for (i in w.indices) if (w[i] == 'е') yield(w.substring(0, i) + 'ё' + w.substring(i + 1))
        for (i in 0..w.length) for (a in ALPHABET) yield(w.substring(0, i) + a + w.substring(i))
    }


    // ---------------------------------------------------------------- приложение
    const val HYPHENS = "fix_hyphen_breaks"
    const val DIGITS = "fix_digit_letters"
    const val TYPOS = "fix_typos"
    private fun on(ctx: Context, key: String) = ctx.getSharedPreferences("SupertonicPrefs", 0).getBoolean(key, true)

    private val wordMemo = HashMap<String, Boolean>()
    @Volatile private var keepStamp = -1L
    @Volatile private var keepWords: Set<String> = emptySet()

    private fun keep(ctx: Context): Set<String> {
        val f = java.io.File(ctx.filesDir, "user_lexicon.json")
        val stamp = if (f.isFile) f.lastModified() xor f.length() else 0L
        if (stamp != keepStamp) {
            keepWords = runCatching { LexiconManager.load(ctx).filter { !it.isRegex }.map { it.term.trim().lowercase() }.toHashSet() }.getOrDefault(emptySet())
            keepStamp = stamp
        }
        return keepWords
    }

    /** Текст с исправленными явными ошибками; без словаря или без кириллицы — как есть. */
    fun apply(ctx: Context, text: String): String = try {
        val hyphens = on(ctx, HYPHENS); val digits = on(ctx, DIGITS); val typos = on(ctx, TYPOS)
        if (!(hyphens || digits || typos) || !CYR.containsMatchIn(text)) text
        else if (!com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.active(ctx) && !com.brahmadeo.supertonic.tts.llm.StressJudgeDictionary.ready(ctx)) text
        else {
            val fixes = ArrayList<Fix>()
            val out = fix(text, { w -> synchronized(wordMemo) {
                wordMemo[w] ?: (com.brahmadeo.supertonic.tts.ruaccent.RuAccent2.known(ctx, w) ?: com.brahmadeo.supertonic.tts.llm.StressJudgeDictionary.isWord(ctx, w)).also {
                    if (wordMemo.size > 200_000) wordMemo.clear(); wordMemo[w] = it }
            } }, typos, keep(ctx), fixes, hyphens, digits)
            if (fixes.isNotEmpty()) DiagLog.i("WordFixer", "Исправлено слов: ${fixes.size} — " +
                fixes.distinct().take(10).joinToString(", ") { "«${it.from}» → «${it.to}»" })
            out
        }
    } catch (e: Exception) { text }
}
