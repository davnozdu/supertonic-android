package com.brahmadeo.supertonic.tts.ruaccent

/** Подготовка предложения для RUAccent 2.0: ссылки и невидимые знаки убираются только для модели, [clean].offsets
 * ведёт каждую букву обратно в исходную строку. Знаки ударения книги (U+0301 и «+») модель тоже не видит. */
internal object AccentText {
    class Clean(val text: String, val offsets: IntArray)

    private const val INVISIBLE = "\u00ad\u200b\u200c\u200d\ufeff\u0301+"
    private const val W = "\\p{L}\\p{N}_"
    // Без \b и \w: их охват в java.util.regex настольной JVM и Android различается.
    private val junk = Regex("(?:https?://|www\\.)\\S+|(?<![$W])[$W.+-]+@[$W-]+\\.[$W.-]+|(?<![$W])[@#][$W./-]{2,}" +
        "|</?[a-z][^>]{0,200}>|&[a-z]{2,10};|&#\\d{2,5};|(?<![$W])[a-z0-9.-]+\\.(?:ru|com|org|net|io|me|рф)(?:/\\S*)?(?![$W])",
        RegexOption.IGNORE_CASE)

    fun clean(text: String): Clean {
        val skip = BooleanArray(text.length)
        if (text.any { it in 'a'..'z' || it in 'A'..'Z' || it == '@' || it == '#' || it == '&' })
            for (m in junk.findAll(text)) for (i in m.range) skip[i] = true
        val out = StringBuilder(text.length); val off = IntArray(text.length); var n = 0; var space = true
        for (i in text.indices) {
            val raw = if (skip[i]) ' ' else text[i]
            if (raw in INVISIBLE) continue
            val c = if (raw == '\t' || (raw != '\n' && Character.isSpaceChar(raw))) ' ' else raw
            if (c == ' ') { if (space) continue; space = true } else space = false
            out.append(c); off[n++] = i
        }
        if (out.isNotEmpty() && out.last() == ' ') { out.setLength(out.length - 1); n-- }
        return Clean(case(out.toString()), off.copyOf(n))
    }

    /** ЗАГОЛОВОК и Заголовок С Прописными читаются как обычный текст (длина не меняется). */
    internal fun case(text: String): String {
        if (text.any { it in 'А'..'Я' || it == 'Ё' } && text.none { it in 'а'..'я' || it == 'ё' }) {
            val low = text.lowercase()
            val i = low.indexOfFirst { it.isLetter() }
            return if (i < 0 || low.length != text.length) text else low.substring(0, i) + low[i].uppercaseChar() + low.substring(i + 1)
        }
        val w = text.split(" ")
        val alpha = w.count { it.isNotEmpty() && it[0].isLetter() }
        if (w.size >= 4 && alpha > 0 && w.count { it.isNotEmpty() && it[0].isUpperCase() } >= .8 * alpha)
            return (listOf(w[0]) + w.drop(1).map { it.lowercase() }).joinToString(" ").let { if (it.length == text.length) it else text }
        return text
    }

    fun plain(s: String) = s.replace('ё', 'е').replace('Ё', 'Е')
    fun key(word: String) = plain(word.lowercase())

    private val end = Regex("[.!?…]+[»”\"')\\]]*(?=\\s)|\\n+")
    private val short = Regex("(?:^|[^\\p{L}])(?:[А-ЯЁ]|г|гг|в|вв|ул|д|кв|стр|см|ср|им|проф|акад|св|тов|гр|руб|коп|тыс|млн|млрд|т|е|п|н|э|др|пр|напр|рис|табл|гл|ч|кн|изд|мн|ед|обл|р|с)\\.$")

    /** Границы предложений [начало, конец). Реплика с ремаркой после «?»/«!» («— Где? — спросил он») не рвётся:
     * следующее слово со строчной или тире означает продолжение. */
    fun sentences(text: String): List<IntRange> {
        val out = ArrayList<IntRange>(); var from = 0
        for (m in end.findAll(text)) {
            val to = m.range.last + 1
            if (to <= from) continue
            if (text[m.range.first] != '\n') {
                var i = to
                while (i < text.length && (text[i].isWhitespace() || text[i] in "«„“\"'([")) { if (text[i] == '\n') break; i++ }
                if (i < text.length && text[i] != '\n') {
                    if (text[i].isLowerCase()) continue
                    if (text[i] in "—–-") {
                        var j = i + 1
                        while (j < text.length && text[j] == ' ') j++
                        if (j < text.length && text[j].isLowerCase()) continue
                    }
                    if (m.value == "." && short.containsMatchIn(text.substring(maxOf(from, m.range.first - 8), to))) continue
                }
            }
            out += from until to; from = to
        }
        if (from < text.length) out += from until text.length
        return out
    }
}
