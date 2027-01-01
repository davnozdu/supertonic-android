package com.brahmadeo.supertonic.tts.cards

import kotlin.math.abs

/** Слух поэта без нейросети: считает слоги и ударения, слышит сбитый шаг и глухую рифму. На вход — стихи со знаками ударения (U+0301);
 * слово без знака подстраивается под размер, как односложное. */
internal object CardVerse {
    class Stanza(val lines: List<String>, /** 0…1 */ val rhyme: Double, /** 0…1 */ val rhythm: Double, /** Что исправить, по строкам. */ val faults: List<String>) {
        val score get() = (rhyme + rhythm) / 2
        val clean get() = faults.isEmpty()
    }

    private const val VOWELS = "аеёиоуыэюяАЕЁИОУЫЭЮЯ"
    private val word = Regex("[\\p{L}\u0301-]+")
    private class Line(val text: String) {
        /** Номера ударных слогов в словах длиннее одного слога. */ val firm = ArrayList<Int>()
        /** Односложные слова и слова без знака. */ val loose = HashSet<Int>()
        var count = 0; var last = ""; var lastAt = 0
        init {
            for (m in word.findAll(text)) {
                val w = m.value; val n = w.count { it in VOWELS }; if (w.none { it.isLetter() }) continue
                last = w; lastAt = count; var k = 0; var found = -1; var yo = -1
                for ((i, c) in w.withIndex()) if (c in VOWELS) { if (w.getOrNull(i + 1) == '\u0301') found = k; if (c == 'ё' || c == 'Ё') yo = k; k++ }
                if (found < 0) found = yo
                if (n > 1 && found >= 0) firm += count + found else for (i in 0 until n) loose += count + i
                count += n
            }
        }
        /** Последний ударный слог строки: на нём держится рифма. */
        val end: Int get() = firm.lastOrNull { it >= lastAt } ?: (count - 1)
    }

    /** Четверостишия текста; строк может быть и не четыре — тогда это уже ошибка. */
    fun stanzas(text: String): List<List<String>> = text.replace("\r", "").split(Regex("\\n[ \\t]*\\n+")).map { b -> b.split('\n').map { it.trim() }.filter { l -> l.any { it.isLetter() } } }
        .filter { it.isNotEmpty() }.flatMap { if (it.size > 4 && it.size % 4 == 0) it.chunked(4) else listOf(it) }

    private val feet = listOf("хорей" to (2 to 0), "ямб" to (2 to 1), "дактиль" to (3 to 0), "амфибрахий" to (3 to 1), "анапест" to (3 to 2))

    fun check(lines: List<String>, ditty: Boolean): Stanza {
        if (lines.size != 4) return Stanza(lines, 0.0, 0.0, listOf("в четверостишии ${lines.size} строк вместо четырёх"))
        val all = lines.map(::Line); val faults = ArrayList<String>()
        // Размер — тот, с которым спорит меньше всего ударений; у частушки только хорей.
        val (name, foot) = (if (ditty) feet.take(1) else feet).minByOrNull { (_, f) -> all.sumOf { l -> l.firm.count { it % f.first != f.second } } * 10 + (if (f.first == 2) 0 else 1) }!!
        var bad = 0
        for ((i, l) in all.withIndex()) {
            val off = l.firm.filter { it % foot.first != foot.second }
            if (off.isNotEmpty()) { bad += off.size; faults += "строка ${i + 1} «${bare(l.text)}»: сбит ритм ($name), ударение падает на ${off.joinToString(" и ") { "${it + 1}-й" }} слог" }
        }
        // Рифмующиеся строки одной длины до последнего ударения, соседние расходятся не больше чем на стопу.
        fun uneven(a: Int, b: Int, free: Int) { if (abs(all[a].end - all[b].end) > free) { bad++; faults += "строки ${a + 1} и ${b + 1} разной длины: ${all[a].count} и ${all[b].count} слогов" } }
        val cross = sound(all[1].last, all[3].last); val first = sound(all[0].last, all[2].last)
        val pairs = (sound(all[0].last, all[1].last) + sound(all[2].last, all[3].last)) / 2; val ring = (sound(all[0].last, all[3].last) + sound(all[1].last, all[2].last)) / 2
        val rhyme: Double
        if (pairs > cross && pairs >= ring) { rhyme = pairs; uneven(0, 1, 0); uneven(2, 3, 0); uneven(0, 2, foot.first) }
        else if (ring > cross) { rhyme = ring; uneven(0, 3, 0); uneven(1, 2, 0); uneven(0, 1, foot.first) }
        else { rhyme = if (ditty) cross else (cross + first) / 2; uneven(0, 2, 0); uneven(1, 3, 0); uneven(0, 1, foot.first) }
        val limit = if (ditty) 9 else 12
        for ((i, l) in all.withIndex()) if (l.count > limit) { bad++; faults += "строка ${i + 1} слишком длинная: ${l.count} слогов" }
        if (rhyme < 0.75) {
            fun told(a: Int, b: Int) { if (sound(all[a].last, all[b].last) < 0.75) faults += "«${bare(all[a].last)}» и «${bare(all[b].last)}» не рифмуются" }
            if (pairs > cross && pairs >= ring) { told(0, 1); told(2, 3) } else if (ring > cross) { told(0, 3); told(1, 2) } else { told(1, 3); if (!ditty) told(0, 2) }
        }
        return Stanza(lines, rhyme, (1 - bad / 4.0).coerceAtLeast(0.0), faults)
    }

    private fun bare(s: String) = s.replace("\u0301", "").trim()

    /** Насколько созвучны концы двух слов: 1 — точная рифма, 0,75 — как в песнях («рядом — надо»), 0 — не рифма. */
    fun sound(a: String, b: String): Double {
        if (bare(a).lowercase() == bare(b).lowercase()) return 0.0
        val x = tail(a); val y = tail(b); if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y) return 1.0
        val p = x.indexOf('|') + 1; val q = y.indexOf('|') + 1
        if (x[p] != y[q]) return 0.0
        val m = x.substring(p + 1); val n = y.substring(q + 1)
        // Мужская рифма на гласный держится на согласном перед ним.
        if (m.isEmpty() || n.isEmpty()) return 0.0
        if (m == n) return 1.0
        fun vowels(s: String) = s.count { it in "аиуэо" }
        if (vowels(m) != vowels(n)) return 0.0
        val u = m.filter { it !in "аиуэо" }; val v = n.filter { it !in "аиуэо" }
        return when { vowels(m) == 0 -> if (u.last() == v.last() && abs(u.length - v.length) <= 1) 0.75 else 0.0; u == v -> 0.9; u.dropLast(1) == v || v.dropLast(1) == u || u.isNotEmpty() && v.isNotEmpty() && (u.startsWith(v.take(1)) && abs(u.length - v.length) <= 1) -> 0.75; else -> 0.0 }
    }

    /** Звучание от ударного гласного до конца, перед чертой — опорный согласный, если слог открытый. */
    private fun tail(w: String): String {
        var s = w.lowercase().replace(Regex("[^\\p{L}\u0301]"), "")
        if ('\u0301' !in s) s = if ('ё' in s) s.replaceFirst("ё", "ё\u0301") else { val v = s.indexOfLast { it in VOWELS }; if (v < 0) return ""; s.substring(0, v + 1) + "\u0301" + s.substring(v + 1) }
        val at = s.lastIndexOf('\u0301') - 1; if (at < 0) return ""
        fun strong(c: Char) = when (c) { 'я' -> 'а'; 'ё' -> 'о'; 'ю' -> 'у'; 'ы' -> 'и'; 'е' -> 'э'; else -> c }
        var rest = s.substring(at + 2).replace("\u0301", "").replace("ться", "ца").replace("тся", "ца")
        if (rest.endsWith("го") && (rest.length == 2 && s[at] in "оёе" || rest.length > 2 && rest[rest.length - 3] in "ое")) rest = rest.dropLast(2) + "во"
        val b = StringBuilder()
        for ((i, c) in rest.withIndex()) {
            if (c == 'ь' || c == 'ъ') continue
            // Без ударения «о» звучит как «а», «е» и «я» — как «и».
            if (c in VOWELS) { b.append(when (c) { 'о', 'а' -> 'а'; 'у', 'ю' -> 'у'; 'я' -> if (i == rest.length - 1) 'а' else 'и'; else -> 'и' }); continue }
            val next = rest.drop(i + 1).firstOrNull { it != 'ь' && it != 'ъ' }
            b.append(if (next == null || next in "пткфсшщцчх") when (c) { 'б' -> 'п'; 'д' -> 'т'; 'г' -> 'к'; 'в' -> 'ф'; 'з' -> 'с'; 'ж' -> 'ш'; else -> c } else c)
        }
        val open = b.isEmpty()
        val before = if (open) s.substring(0, at).lastOrNull { it != 'ь' && it != 'ъ' && it != '\u0301' }?.let { if (it in VOWELS) "й" else it.toString() }.orEmpty() else ""
        return before + "|" + strong(s[at]) + b
    }
}
