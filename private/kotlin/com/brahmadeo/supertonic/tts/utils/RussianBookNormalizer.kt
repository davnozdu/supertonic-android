package com.brahmadeo.supertonic.tts.utils

/** Offline book normalization. Runs before stress restoration; preserves author punctuation.
 * Ambiguous case is left nominative instead of inventing a different number or noun. */
object RussianBookNormalizer {
    private val patterns = java.util.concurrent.ConcurrentHashMap<String,Regex>()
    private fun rx(pattern: String, option: RegexOption? = null): Regex = patterns.getOrPut(pattern + option) { if(option==null) Regex(pattern) else Regex(pattern,option) }
    private val numbers = RussianNumberNormalizer()
    enum class Case { NOM, GEN, DAT, ACC, INS, PRE }
    private val forms = listOf(
        "ноль|нуля|нулю|ноль|нулём|нуле", "один|одного|одному|один|одним|одном",
        "одна|одной|одной|одну|одной|одной", "одно|одного|одному|одно|одним|одном",
        "два|двух|двум|два|двумя|двух", "две|двух|двум|две|двумя|двух",
        "три|трёх|трём|три|тремя|трёх", "четыре|четырёх|четырём|четыре|четырьмя|четырёх",
        "пять|пяти|пяти|пять|пятью|пяти", "шесть|шести|шести|шесть|шестью|шести",
        "семь|семи|семи|семь|семью|семи", "восемь|восьми|восьми|восемь|восемью|восьми",
        "девять|девяти|девяти|девять|девятью|девяти", "десять|десяти|десяти|десять|десятью|десяти",
        "одиннадцать|одиннадцати|одиннадцати|одиннадцать|одиннадцатью|одиннадцати",
        "двенадцать|двенадцати|двенадцати|двенадцать|двенадцатью|двенадцати",
        "тринадцать|тринадцати|тринадцати|тринадцать|тринадцатью|тринадцати",
        "четырнадцать|четырнадцати|четырнадцати|четырнадцать|четырнадцатью|четырнадцати",
        "пятнадцать|пятнадцати|пятнадцати|пятнадцать|пятнадцатью|пятнадцати",
        "шестнадцать|шестнадцати|шестнадцати|шестнадцать|шестнадцатью|шестнадцати",
        "семнадцать|семнадцати|семнадцати|семнадцать|семнадцатью|семнадцати",
        "восемнадцать|восемнадцати|восемнадцати|восемнадцать|восемнадцатью|восемнадцати",
        "девятнадцать|девятнадцати|девятнадцати|девятнадцать|девятнадцатью|девятнадцати",
        "двадцать|двадцати|двадцати|двадцать|двадцатью|двадцати",
        "тридцать|тридцати|тридцати|тридцать|тридцатью|тридцати",
        "сорок|сорока|сорока|сорок|сорока|сорока",
        "пятьдесят|пятидесяти|пятидесяти|пятьдесят|пятьюдесятью|пятидесяти",
        "шестьдесят|шестидесяти|шестидесяти|шестьдесят|шестьюдесятью|шестидесяти",
        "семьдесят|семидесяти|семидесяти|семьдесят|семьюдесятью|семидесяти",
        "восемьдесят|восьмидесяти|восьмидесяти|восемьдесят|восемьюдесятью|восьмидесяти",
        "девяносто|девяноста|девяноста|девяносто|девяноста|девяноста",
        "сто|ста|ста|сто|ста|ста", "двести|двухсот|двумстам|двести|двумястами|двухстах",
        "триста|трёхсот|трёмстам|триста|тремястами|трёхстах",
        "четыреста|четырёхсот|четырёмстам|четыреста|четырьмястами|четырёхстах",
        "пятьсот|пятисот|пятистам|пятьсот|пятьюстами|пятистах",
        "шестьсот|шестисот|шестистам|шестьсот|шестьюстами|шестистах",
        "семьсот|семисот|семистам|семьсот|семьюстами|семистах",
        "восемьсот|восьмисот|восьмистам|восемьсот|восемьюстами|восьмистах",
        "девятьсот|девятисот|девятистам|девятьсот|девятьюстами|девятистах",
        "тысяча|тысячи|тысяче|тысячу|тысячей|тысяче", "тысячи|тысяч|тысячам|тысячи|тысячами|тысячах",
        "тысяч|тысяч|тысячам|тысяч|тысячами|тысячах", "миллион|миллиона|миллиону|миллион|миллионом|миллионе",
        "миллиона|миллионов|миллионам|миллиона|миллионами|миллионах", "миллионов|миллионов|миллионам|миллионов|миллионами|миллионах",
        "миллиард|миллиарда|миллиарду|миллиард|миллиардом|миллиарде", "миллиарда|миллиардов|миллиардам|миллиарда|миллиардами|миллиардах",
        "миллиардов|миллиардов|миллиардам|миллиардов|миллиардами|миллиардах"
    ).map { it.split('|') }.associateBy { it[0] }
    private val ordinalRoots = mapOf(1 to "перв",2 to "втор",3 to "треть",4 to "четвёрт",5 to "пят",6 to "шест",7 to "седьм",8 to "восьм",9 to "девят",10 to "десят",11 to "одиннадцат",12 to "двенадцат",13 to "тринадцат",14 to "четырнадцат",15 to "пятнадцат",16 to "шестнадцат",17 to "семнадцат",18 to "восемнадцат",19 to "девятнадцат",20 to "двадцат",30 to "тридцат",40 to "сороков",50 to "пятидесят",60 to "шестидесят",70 to "семидесят",80 to "восьмидесят",90 to "девяност",100 to "сот",200 to "двухсот",300 to "трёхсот",400 to "четырёхсот",500 to "пятисот",600 to "шестисот",700 to "семисот",800 to "восьмисот",900 to "девятисот",1000 to "тысячн",2000 to "двухтысячн",3000 to "трёхтысячн",4000 to "четырёхтысячн",5000 to "пятитысячн",6000 to "шеститысячн",7000 to "семитысячн",8000 to "восьмитысячн",9000 to "девятитысячн")
    // Stressed ending: второй, шестой, седьмой, восьмой, сороковой (not -ый).
    private val stressedOrdinals = setOf("втор","шест","седьм","восьм","сороков")
    fun cardinal(n: Long, case: Case = Case.NOM, feminine: Boolean = false): String {
        var base = numbers.spellInteger(n)
        if (feminine && base.endsWith("один")) base = base.removeSuffix("один")+"одна"
        if (feminine && base.endsWith("два")) base = base.removeSuffix("два")+"две"
        return base.split(' ').joinToString(" ") { forms[it]?.get(case.ordinal) ?: it }
    }
    fun ordinal(n: Int, ending: String): String {
        fun last(root: String) = when {
            root == "треть" -> "трет" + thirdEnding(ending)
            ending == "ый" && root in stressedOrdinals -> root + "ой"
            else -> root + ending
        }
        ordinalRoots[n]?.let { return last(it) }
        val tail = if (n % 100 in 1..19) n%100 else if (n%10 != 0) n%10 else if (n%100 != 0) n%100 else n%1000
        val root = ordinalRoots[tail] ?: return cardinal(n.toLong())
        // Only the last word is ordinal; a leading thousand is read without "одна":
        // "тысяча девятьсот девяносто первого", not "одна тысяча ...".
        val head = cardinal((n-tail).toLong()).takeIf { n != tail }.orEmpty().let { if (it.startsWith("одна тысяча")) it.removePrefix("одна ") else it }
        return (if (head.isEmpty()) "" else "$head ") + last(root)
    }
    private fun thirdEnding(ending: String) = mapOf("ый" to "ий","ая" to "ья","ое" to "ье","ого" to "ьего","ому" to "ьему","ом" to "ьем",
        "ым" to "ьим","ую" to "ью","ой" to "ьей","ые" to "ьи","ых" to "ьих","ыми" to "ьими")[ending] ?: ending
    private fun plural(n: Long, one: String, few: String, many: String): String = when {
        kotlin.math.abs(n)%100 in 11..14 -> many
        kotlin.math.abs(n)%10==1L -> one
        kotlin.math.abs(n)%10 in 2..4 -> few
        else -> many
    }
    private fun unitForm(n: Long, unit: List<String>, case: Case): String {
        if(case==Case.NOM || case==Case.ACC) return plural(n,unit[0],unit[1],unit[2])
        val first=unit[0].substringBefore(' ');val tail=unit[0].substringAfter(' ',"").let { if(it.isEmpty()) "" else " $it" }
        if(first=="евро") return first
        val single=kotlin.math.abs(n)%10==1L && kotlin.math.abs(n)%100!=11L
        val soft=first.endsWith("ль")
        val stem=if(soft) first.dropLast(1) else first
        val form=when(case) {
            Case.GEN -> if(single) stem+if(soft) "я" else "а" else unit[2].substringBefore(' ')
            Case.DAT -> stem+if(single) { if(soft) "ю" else "у" } else if(soft) "ям" else "ам"
            Case.INS -> stem+if(single) { if(soft) "ём" else "ом" } else if(soft) "ями" else "ами"
            Case.PRE -> stem+if(single) "е" else if(soft) "ях" else "ах"
            else -> first
        }
        return form+tail
    }
    internal fun inferredCase(before: String, after: String = ""): Case {
        val last = rx("[а-яё]+").findAll(before.lowercase()).lastOrNull()?.value
        val next=rx("[а-яё]+").find(after.lowercase())?.value.orEmpty()
        if(last in setOf("в","на") && (next.endsWith("ах") || next.endsWith("ях"))) return Case.PRE
        if(last in setOf("с","со") && next in setOf("лет","часов","минут","секунд","дней")) return Case.GEN
        return when(last) {
            "без","до","из","от","около","после","для","более","менее","нет","лишился","достиг","достигли","требует","хватает" -> Case.GEN
            "к","по" -> Case.DAT
            "между","перед","над","с","со" -> Case.INS
            "о","об","при" -> Case.PRE
            else -> Case.NOM
        }
    }
    // Latin abbreviations are expanded before foreign-language routing.
    fun abbreviations(text: String): String {
        var t=text
        for ((key,value) in mapOf("Wi-Fi" to "вай-фай","hi-fi" to "хай-фай","WIFI" to "вайфай","SIM" to "сим","PIN" to "пин","GIF" to "гиф","MIDI" to "миди"))
            t=rx("(?<![\\p{L}])${Regex.escape(key)}(?![\\p{L}])",RegexOption.IGNORE_CASE).replace(t,value)
        return t
    }
    private val romanValues = mapOf('I' to 1, 'V' to 5, 'X' to 10, 'L' to 50, 'C' to 100, 'D' to 500, 'M' to 1000)
    private fun roman(value: String): Int? {
        val s = value.uppercase()
        var n = 0; var prev = 0
        for (c in s.reversed()) { val v = romanValues[c] ?: return null; n += if (v < prev) -v else v; prev = maxOf(prev, v) }
        return n.takeIf { it in 1..3999 && toRoman(it) == s }
    }
    private fun toRoman(n: Int): String {
        val table = listOf(1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I")
        var rest = n; val out = StringBuilder()
        for ((v, r) in table) while (rest >= v) { out.append(r); rest -= v }
        return out.toString()
    }
    private val masculineCountStems = listOf("тысячелет", "столет", "раздел", "квартал", "созыв", "съезд", "класс", "век", "том")
    private val feminineCountStems = listOf("глав", "част", "книг", "сери")
    /** Ordinal ending agreeing with a counted noun form: "веке" -> "ом", "главы" -> "ой", "Том" -> "ый". */
    private fun agreeing(noun: String): String {
        val w = noun.lowercase()
        feminineCountStems.firstOrNull { w.startsWith(it) }?.let { stem -> return when (w.removePrefix(stem)) {
            "ы", "и", "е", "ой", "ью", "ей", "ии", "ах", "ям", "ам", "ами", "ями", "ях" -> "ой"
            "у", "ю" -> "ую"
            else -> "ая"
        } }
        val stem = masculineCountStems.firstOrNull { w.startsWith(it) } ?: return "ый"
        return when (w.removePrefix(stem)) {
            "ие" -> "ое"; "ия", "а" -> "ого"; "ию", "у" -> "ому"; "ием", "ом", "ем" -> "ым"; "ии", "е" -> "ом"
            "ы", "и" -> "ый"; "ов", "ий" -> "ого"; "ах", "иях" -> "ом"; "ам", "иям" -> "ому"; "ами", "иями" -> "ым"
            else -> "ый"
        }
    }
    private val NUMERAL_STEMS = listOf("перв", "втор", "трет", "четвёрт", "пят", "шест", "седьм", "восьм", "девят", "десят",
        "одиннадцат", "двенадцат", "тринадцат", "четырнадцат", "пятнадцат", "шестнадцат", "семнадцат", "восемнадцат",
        "девятнадцат", "двадцат", "тридцат", "сороков", "пятидесят", "шестидесят", "семидесят", "восьмидесят", "девяност", "сот")
    private fun thirdToHard(ending: String) = mapOf("ий" to "ый", "ья" to "ая", "ье" to "ое", "ьего" to "ого", "ьему" to "ому", "ьем" to "ом",
        "ьим" to "ым", "ью" to "ую", "ьей" to "ой", "ьих" to "ых", "ьими" to "ыми")[ending] ?: ending
    /** Ordinal endings a listed numeral copies from the one before it, longest first. */
    private val LIST_ENDINGS = listOf("ьими", "ьего", "ьему", "ыми", "ьей", "ьим", "ьих", "ьем", "ого", "ому",
        "ый", "ой", "ая", "ую", "ое", "ые", "ых", "ым", "ом", "ий", "ья", "ье", "ью")
    private val femaleRulers = listOf("екатерин", "елизавет", "анн", "мари", "виктори", "изабелл", "елен", "ольг", "софи")
    /** Ordinal ending after a ruler's name in any case: Пётр I, Петра I, при Петре I, Екатериной II. */
    private fun afterName(name: String): String {
        val w = name.lowercase()
        if (femaleRulers.any { w.startsWith(it) }) return when {
            w.endsWith("у") || w.endsWith("ю") -> "ую"
            w.endsWith("ы") || w.endsWith("и") || w.endsWith("е") || w.endsWith("ой") || w.endsWith("ей") -> "ой"
            else -> "ая"
        }
        return when {
            w.endsWith("ом") || w.endsWith("ем") || w.endsWith("ём") -> "ым"
            w.endsWith("а") || w.endsWith("я") -> "ого"
            w.endsWith("у") || w.endsWith("ю") -> "ому"
            w.endsWith("е") -> "ом"
            else -> "ый"
        }
    }
    private val romanNouns = "век|глав|том|част|раздел|съезд|созыв|тысячелет|столет|класс|квартал|сери|книг"
    /** Nouns labelled by a number after them ("глава 3", "том 2"): the number is an ordinal like a Roman one. */
    private const val LABEL_NOUNS = "глав|том|част|раздел|книг|сери"
    private const val LIST_JOIN = "\\s*(?:,|и|или|—|–|-)\\s*"
    private val prepositions = setOf("в", "во", "на", "о", "об", "обо", "при", "по", "к", "ко", "из", "изо", "от", "до", "у", "без",
        "для", "с", "со", "за", "над", "под", "перед", "между", "после", "около", "про", "через")
    /** Plural ending for numerals listed after an ambiguous noun form ("тома", "главы": genitive singular or
     * nominative/accusative plural) when no preposition governs it: "Тома I и II лежали" -> "Тома первый и второй",
     * "Читай главы III и IV" -> "главы третью и четвёртую". null = keep the singular-case reading. */
    private fun listedPlural(noun: String, before: String): String? {
        val w = noun.lowercase()
        val feminine = feminineCountStems.firstOrNull { w.startsWith(it) }
        val ambiguous = if (feminine != null) w.removePrefix(feminine) in setOf("ы", "и")
            else masculineCountStems.firstOrNull { w.startsWith(it) }?.let { w.removePrefix(it) in setOf("а", "я") } == true
        if (!ambiguous) return null
        val words = rx("[а-яё]+|[^а-яё\\s]+").findAll(before.lowercase()).map { it.value }.toList()
            .dropLastWhile { it in setOf("эти", "все", "те", "обе", "оба", "наши", "мои", "его", "её", "их", "свои", "же") }
        val previous = words.lastOrNull()
        if (previous in prepositions) return null
        if (feminine == null) return "ый"
        // Feminine nominative and accusative differ: an object of a verb (or "см.") takes -ую.
        val verb = previous == "см" || words.size >= 2 && words[words.size - 2] == "см" && previous == "." ||
            previous != null && previous.length > 2 && previous.first().isLetter() &&
            listOf("ть", "ти", "л", "ла", "ли", "ло", "ешь", "ете", "ем", "ит", "ят", "ют", "ут", "ай", "йте", "ите").any { previous.endsWith(it) } &&
            previous !in setOf("или", "были", "было", "был", "была", "будут", "стали", "стало")
        return if (verb) "ую" else "ая"
    }
    /** Roman numerals never reach the foreign-language engine as Latin letters: "Пётр I" -> "Пётр Первый",
     * "в XVIII веке" -> "в восемнадцатом веке", "глава II" -> "глава вторая", a line "IV." -> "Глава четвёртая." */
    fun romanNumerals(input: String): String {
        // EPUBs use both Latin letters and dedicated Unicode Roman number characters (Ⅰ, Ⅳ, Ⅻ, ⅩⅧ).
        val text = rx("[\\u2160-\\u217f]+").replace(input) {
            java.text.Normalizer.normalize(it.value, java.text.Normalizer.Form.NFKC).uppercase()
        }
        // Arabic labels after a label noun read like Roman ones: "главы 3 и 4" -> "главы III и IV", "с 3 по 5".
        var t = rx("(?<![\\p{L}])((?:$LABEL_NOUNS)[а-яё]*)(\\s+(?:с\\s+)?)(\\d{1,3})((?:(?:$LIST_JOIN|\\s+по\\s+)\\d{1,3})*)(?![\\d\\p{L}]|[.,:]\\d)",
            RegexOption.IGNORE_CASE).replace(text) { m ->
            val next = rx("^\\s*([а-яё]+)", RegexOption.IGNORE_CASE).find(text.substring(m.range.last + 1))?.groupValues?.get(1).orEmpty()
            if (RussianDates.looksCounted(next) || rx("\\d+").findAll(m.groupValues[3] + m.groupValues[4]).any { it.value.toInt() == 0 })
                return@replace m.value
            m.groupValues[1] + m.groupValues[2] + toRoman(m.groupValues[3].toInt()) +
                rx("\\d{1,3}").replace(m.groupValues[4]) { toRoman(it.value.toInt()) }
        }
        // "главы с III по V" -> "главы с третьей по пятую", "тома с I по III" -> "тома с первого по третий".
        t = rx("(?<![\\p{L}])((?:$romanNouns)[а-яё]*)(\\s+с\\s+)([IVXLCDM]{1,8})(\\s+по\\s+)([IVXLCDM]{1,8})(?![\\p{L}\\d])", RegexOption.IGNORE_CASE).replace(t) { m ->
            val from = roman(m.groupValues[3]) ?: return@replace m.value
            val to = roman(m.groupValues[5]) ?: return@replace m.value
            val feminine = feminineCountStems.any { m.groupValues[1].lowercase().startsWith(it) }
            m.groupValues[1] + m.groupValues[2] + ordinal(from, if (feminine) "ой" else "ого") + m.groupValues[4] + ordinal(to, if (feminine) "ую" else "ый")
        }
        t = rx("(?mi)^(\\s*)([IVXLCDM]{1,8})\\.?(\\s*)$").replace(t) { m ->
            val n = roman(m.groupValues[2]) ?: return@replace m.value
            m.groupValues[1] + "Глава " + ordinal(n, "ая") + "." + m.groupValues[3]
        }
        t = rx("(?<![\\p{L}\\d])([IVXLCDM]{1,8})(?=\\s+(?:$romanNouns))", RegexOption.IGNORE_CASE).replace(t) { m ->
            if (m.value != m.value.uppercase()) return@replace m.value
            val n = roman(m.value) ?: return@replace m.value
            val noun = rx("[а-яёА-ЯЁ]+").find(t.substring(m.range.last + 1))?.value.orEmpty()
            ordinal(n, agreeing(noun))
        }
        t = rx("(?<![\\p{L}])((?:$romanNouns)[а-яё]*)\\s+([IVXLCDM]{1,8})(?![\\p{L}\\d])", RegexOption.IGNORE_CASE).replace(t) { m ->
            val n = roman(m.groupValues[2]) ?: return@replace m.value
            val listed = rx("^$LIST_JOIN[IVXLCDM]{1,8}(?![\\p{L}\\d])").containsMatchIn(t.substring(m.range.last + 1))
            val plural = if (listed) listedPlural(m.groupValues[1], t.substring(0, m.range.first)) else null
            m.groupValues[1] + " " + ordinal(n, plural ?: agreeing(m.groupValues[1]))
        }
        t = rx("(?<![\\p{L}])([А-ЯЁ][а-яё]{1,15})\\s+([IVXLCDM]{1,6})(?![\\p{L}\\d])").replace(t) { m ->
            val n = roman(m.groupValues[2]) ?: return@replace m.value
            if (n > 40) m.value else m.groupValues[1] + " " + ordinal(n, afterName(m.groupValues[1])).replaceFirstChar(Char::uppercaseChar)
        }
        // A numeral listed after another one ("тома I и II", "XIX, XX века") takes the same ending; a lone one inside
        // Russian text must not reach the foreign engine as Latin letters either.
        // Repeated until stable: matches cannot overlap, so "третьего, IV и V" needs one pass per numeral.
        while (true) {
            val before = t
            t = rx("([а-яё]+)($LIST_JOIN)([IVXLCDM]{1,8})(?![\\p{L}\\d])").replace(t) { m ->
                val n = roman(m.groupValues[3]) ?: return@replace m.value
                val previous = m.groupValues[1].lowercase()
                var ending = LIST_ENDINGS.firstOrNull { previous.endsWith(it) && NUMERAL_STEMS.any { s -> previous.startsWith(s) } }
                    ?: return@replace m.value
                // "второй" is masculine nominative after a masculine noun ("Том I, II, III"), not feminine -ой.
                if (ending == "ой" && stressedOrdinals.any { previous == it + "ой" }) {
                    val noun = rx("(?<![\\p{L}])(?:$romanNouns)[а-яё]*", RegexOption.IGNORE_CASE)
                        .findAll(t.substring(maxOf(0, m.range.first - 80), m.range.first)).lastOrNull()?.value?.lowercase()
                    if (noun != null && feminineCountStems.none { noun.startsWith(it) }) ending = "ый"
                }
                m.groupValues[1] + m.groupValues[2] + ordinal(n, thirdToHard(ending))
            }
            t = rx("(?<![\\p{L}\\d])([IVXLCDM]{1,8})($LIST_JOIN)([а-яё]+)").replace(t) { m ->
                val n = roman(m.groupValues[1]) ?: return@replace m.value
                val next = m.groupValues[3].lowercase()
                if (NUMERAL_STEMS.none { next.startsWith(it) }) return@replace m.value
                val ending = LIST_ENDINGS.firstOrNull { next.endsWith(it) } ?: return@replace m.value
                ordinal(n, thirdToHard(ending)) + m.groupValues[2] + m.groupValues[3]
            }
            if (t == before) return leftoverRoman(t)
        }
    }

    /** What the rules above left as Latin letters inside Russian text. A reader can glue a chapter number to the next
     * sentence ("XI Княгиня вошла.", "IV. Генерал…"), or a numeral stands without a counted noun ("XII—XIII"):
     * the foreign engine would read it in English. Only valid upper-case numerals whose neighbours are Russian, never
     * next to a Latin word ("I love you", "Louis XIV of France" stay foreign). */
    private fun leftoverRoman(input: String): String {
        // A chapter number at the start of a line followed by a new Russian sentence.
        var t = rx("(?m)^(\\s*)([IVXLCDM]{1,8})\\.?[ \\t]+(?=[«\"„(—–-]?\\s*[А-ЯЁ])").replace(input) { m ->
            val n = roman(m.groupValues[2])?.takeIf { it <= 200 } ?: return@replace m.value
            m.groupValues[1] + "Глава " + ordinal(n, "ая") + ". "
        }
        val token = rx("(?<![\\p{L}\\d])([IVXLCDM]{1,8})(?![\\p{L}\\d])")
        t = token.replace(t) { m ->
            // Book numerals stay small; "MIX", "DC", a size "L" are words or letters, not numbers.
            val n = roman(m.value)?.takeIf { it <= 300 } ?: return@replace m.value
            if (m.value.length == 1 && m.value !in setOf("I", "V", "X")) return@replace m.value
            // A sentence that also has a real Latin word is a foreign quote or a brand: leave it to the foreign engine.
            val start = maxOf(t.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'), m.range.first - 1), 0)
            val end = t.indexOfAny(charArrayOf('.', '!', '?', '\n'), m.range.last + 1).let { if (it < 0) t.length else it }
            if (rx("[A-Za-z]+").findAll(t.substring(start, end)).any { roman(it.value) == null }) return@replace m.value
            val before = rx("([\\p{L}]+)[^\\p{L}]*$").find(t.substring(0, m.range.first))?.groupValues?.get(1)
            val after = rx("^[^\\p{L}]*([\\p{L}]+)").find(t.substring(m.range.last + 1))?.groupValues?.get(1)
            fun latinWord(w: String?) = w != null && roman(w) == null && w.any { it in 'A'..'Z' || it in 'a'..'z' }
            fun russian(w: String?) = w != null && w.any { it in 'Ѐ'..'ӿ' }
            if (latinWord(before) || latinWord(after)) return@replace m.value
            // A single letter needs Russian on both sides ("в V веке" is handled above; "Пункт V." is Russian too).
            val context = if (m.value.length == 1) russian(before) && (after == null || russian(after) || roman(after) != null)
                          else russian(before) || russian(after) || (before == null && after == null) || roman(before ?: "") != null || roman(after ?: "") != null
            if (!context) m.value else cardinal(n.toLong())
        }
        return t
    }
    private val letterNames=mapOf('А' to "а",'Б' to "бэ",'В' to "вэ",'Г' to "гэ",'Д' to "дэ",'Е' to "е",'Ё' to "ё",'Ж' to "жэ",'З' to "зэ",'И' to "и",'Й' to "и краткое",'К' to "ка",'Л' to "эль",'М' to "эм",'Н' to "эн",'О' to "о",'П' to "пэ",'Р' to "эр",'С' to "эс",'Т' to "тэ",'У' to "у",'Ф' to "эф",'Х' to "ха",'Ц' to "цэ",'Ч' to "че",'Ш' to "ша",'Щ' to "ща",'Ъ' to "твёрдый знак",'Ы' to "ы",'Ь' to "мягкий знак",'Э' to "э",'Ю' to "ю",'Я' to "я")
    /** Read as words: pronounceable abbreviations. */
    private val wordAcronyms=setOf("ВУЗ","НАТО","СМИ","ООН","МИД","ГУЛАГ","ТАСС","МХАТ","ГОСТ","ЗАГС","МКАД","РАН","ГЭС","ТЭЦ","ОМОН","СИЗО","ВАК","НИИ","ЮНЕСКО","ОПЕК","НЭП","ВОХР","МОПР","ЦУМ","ГУМ","МХТ","ДОСААФ","ГОЭЛРО","ЖЭК","ТЮЗ")
    /** Read by letters even though a vowel would allow a word. */
    private val letterAcronyms=setOf("ГИБДД","ЕГЭ","ОГЭ","ОГПУ","ЕС","ИИ","ИП","ООО","ОАО","ЗАО","ПАО","АО","АЭС","ЕАЭС","ОРВИ","ЭВМ","ВОВ","ЕГРЮЛ","УФСИН","ОБЖ","СНГ","ВЧК","ЧК","США","МГУ","ЦРУ","ВДНХ","ОКБ","ИТ","ПО","УК","ИНН","ОВД","ЕРЦ","СИ","ГПУ","ВГУ","ЛГУ","МВТУ","ПТУ","РСФСР","ОТК","РЖД","МФЦ","ЖКУ")
    private val vowelsUpper="АЕЁИОУЫЭЮЯ"
    /** Spoken forms that are not the plain letter names. */
    private val spokenAcronyms=mapOf("США" to "сэшэа́","ЕГЭ" to "егэ́","ОГЭ" to "огэ́")
    /** Russian capital abbreviations: by letters or as a word (НАТО -> нато). Without a vowel or listed as spelled ->
     * the letter names as ONE word, stressed on the last syllable, as they are said (СССР -> эсэсэсэ́р, ФСБ -> эфэсбэ́):
     * written "эф-эс-бэ" the models read three words with breaks between them. Anything else (shouted КТО, ВСЁ, ДА,
     * headings) -> a word. */
    /** Ordinary words that a shouted line writes in capitals and the vowel-at-the-edge rule would otherwise spell. */
    private val shoutedWords=setOf("КТО","ЧТО","ГДЕ","СТО","ТАК","ВОТ","ВОН","ТАМ","ТУТ","ЭТО","ЭТА","ЭТИ","ОНА","ОНИ","ОНО","ЕГО","ЕЁ","ЕЩЁ","ЕЩЕ",
        "УЖЕ","ИЛИ","МНЕ","ТЫ","ВЫ","МЫ","ОН","ДА","НЕТ","СТОЙ","СТОП","ЖДИ","ИДИ","УРА","ОЙ","ЭЙ","АХ","ОХ","ВСЕ","ВСЁ","ДВА","ТРИ","РАЗ",
        "ЧТОБ","КАК","ВСЕХ","ЛИШЬ","ТОТ","ТЕ","ТО","АГА","УГУ","ОКО","ЭХО","ИГО","АЛЛО","ДЯДЯ","ТЁТЯ")
    /** Spelled: no vowel, listed, or one vowel at an edge of two or more consonants (ФСО, АКБ; after the fork). */
    private fun spelledAcronym(a: String): Boolean {
        if (a in wordAcronyms || a in shoutedWords) return false
        if (a in letterAcronyms || a.none { it in vowelsUpper }) return true
        val inner=when { a.first() in vowelsUpper -> a.drop(1); a.last() in vowelsUpper -> a.dropLast(1); else -> return false }
        return inner.length >= 2 && inner.none { it in vowelsUpper || it in "ЪЬЙ" }
    }
    /** Letter names glued into one word, stressed on the last letter's vowel; [ending] follows the stressed name. */
    private fun spellAcronym(a: String, ending: String = ""): String {
        val names=a.map { letterNames.getValue(it) }
        // "и краткое", "твёрдый знак" are several words: keep them apart rather than glue them.
        if (names.any { ' ' in it }) return names.joinToString(" ")+ending
        val word=names.joinToString("")
        val last=word.indexOfLast { it in "аеёиоуыэюя" }
        return (if (last < 0 || word[last]=='ё') word else word.substring(0, last+1)+"\u0301"+word.substring(last+1))+ending
    }
    fun acronyms(text: String): String {
        // With a case ending or suffix (after the fork's RussianCaps): БТРом -> бэтээ́ром, ФСБшники -> эфэсбэ́шники, ТВ-шоу.
        val withTail=rx("(?<![\\p{L}])([А-ЯЁ]{2,5})(-?)([а-яё]{1,8})(?![\\p{L}])").replace(text) { m ->
            val a=m.groupValues[1]
            if (a !in spokenAcronyms && spelledAcronym(a)) spellAcronym(a, m.groupValues[2]+m.groupValues[3]) else m.value
        }
        return rx("(?<![\\p{L}])[А-ЯЁ]{2,8}(?![\\p{L}])").replace(withTail) { m ->
            val a=m.value
            spokenAcronyms[a] ?: if (spelledAcronym(a)) spellAcronym(a) else a.lowercase()
        }
    }
    /** [dates] = false leaves calendar dates and years to the caller (the LLM path expands them with spans). */
    fun normalize(text: String, expandNumbers: Boolean = true, dates: Boolean = true): String {
        var t=abbreviations(BookTextSpacing.normalize(text))
        t=rx("(?<=[а-яёА-ЯЁ])-\\s*\\r?\\n\\s*(?=[а-яёА-ЯЁ])").replace(t,"")
        t=rx("\\[\\d{1,5}]").replace(t,"")
        // Footnote marks after a word or its punctuation («слово¹», «слово.*»): an LLM wrote them as digits and the
        // whole paragraph failed. Units keep theirs (км², м³) and «* * *» separators stand alone.
        t=rx("(?<=[\\p{L}]{3}|[.,!?;:…»”)\\]])(?:[¹²³⁴⁵⁶⁷⁸⁹⁰]+|\\*{1,3})(?=[\\s\\p{P}]|$)").replace(t,"")
        for ((key,value) in mapOf("т. е." to "то есть","т.е." to "то есть","т. д." to "так далее","т.д." to "так далее","т. п." to "тому подобное","т.п." to "тому подобное","т.к." to "так как","г-н" to "господин","г-жа" to "госпожа"))
            t=rx("(?<![\\p{L}])${Regex.escape(key)}",RegexOption.IGNORE_CASE).replace(t,value)
        t=rx("([\\$€₽])\\s*(\\d+(?:[,.]\\d+)?)").replace(t) { "${it.groupValues[2]} ${it.groupValues[1]}" }
        if (dates) t=RussianDates.expand(t).text
        t=romanNumerals(t)
        t=rx("(?<!\\d)(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?!\\d)").replace(t) { m ->
            val h=m.groupValues[1].toLong();val min=m.groupValues[2].toLong();val sec=m.groupValues[3].toLongOrNull()
            if (h>23 || min>59 || (sec!=null && sec>59)) m.value else
                "${cardinal(h)} ${plural(h,"час","часа","часов")} ${cardinal(min,feminine=true)} ${plural(min,"минута","минуты","минут")}" +
                (sec?.let { " ${cardinal(it,feminine=true)} ${plural(it,"секунда","секунды","секунд")}" } ?: "")
        }
        // Telephone punctuation marks identify the format; ordinary long integers stay whole.
        t=rx("(?<!\\d)(?:\\+7|8)[ -]?\\(?\\d{3}\\)?[ -]\\d{3}[ -]\\d{2}[ -]\\d{2}(?!\\d)").replace(t) { m ->
            val digits=m.value.filter(Char::isDigit); val pre=if(m.value.startsWith('+')) "плюс " else ""
            pre+listOf(digits.take(1),digits.substring(1,4),digits.substring(4,7),digits.substring(7,9),digits.substring(9)).joinToString(" ") { g ->
                if (g.startsWith('0')) g.map { numbers.spellInteger((it-'0').toLong()) }.joinToString(" ") else cardinal(g.toLong())
            }
        }
        // "1 500 км" is one number: join digit groups before ordinals, ranges and units read "500 км" alone ("один пятьсот").
        t=rx("(?<![\\p{L}\\d])(\\d{1,3}(?:[ \\u00a0\\u202f]\\d{3})+)(?![\\p{L}\\d])").replace(t) { it.value.filterNot(Char::isWhitespace) }
        t=rx("(?<!\\d)(\\d{1,2})/(\\d{1,2})(?!\\d)").replace(t) { m ->
            val n=m.groupValues[1].toLong(); val den=m.groupValues[2].toInt()
            if (den !in 2..99) m.value else cardinal(n,feminine=true)+" "+ordinal(den,plural(n,"ая","ых","ых"))
        }
        t=rx("(?<![\\p{L}\\d_])(\\d+)-(ыми|ого|ому|ый|ая|ое|ую|ой|ых|ым|ом|го|му|ми|й|я|е|ю|х|м)(?![\\p{L}\\d_])").replace(t) { m ->
            val n=m.groupValues[1].toIntOrNull() ?: return@replace m.value
            val plural=rx("^\\s+год").containsMatchIn(t.substring(m.range.last+1))
            val ending=if(plural && m.groupValues[2]=="е") "ые"
                else mapOf("й" to "ый","я" to "ая","е" to "ое","ю" to "ую","го" to "ого","му" to "ому","м" to "ом","х" to "ых","ми" to "ыми")[m.groupValues[2]] ?: m.groupValues[2]
            ordinal(n,ending)
        }
        val rangeUnits=mapOf("км" to "километров","м" to "метров","см" to "сантиметров","мм" to "миллиметров","кг" to "килограммов","г" to "граммов","л" to "литров","руб." to "рублей","%" to "процентов","°" to "градусов")
        // "10-15 человек" -> "от десяти до пятнадцати человек"; the second number must be larger (no ISO dates or codes).
        t=rx("(?<![\\p{L}\\d.,:/-])(\\d{1,4})\\s*[-–—]\\s*(\\d{1,4})(?![\\d.,:/-]\\d|[\\p{L}\\d])(\\s*(?:км|мм|см|кг|руб\\.|м|г|л|%|°)(?![\\p{L}]))?").replace(t) { m ->
            val a=m.groupValues[1].toLong(); val b=m.groupValues[2].toLong()
            if (b <= a) return@replace m.value
            val unit=m.groupValues[3].trim()
            // Year spans ("1941–1945 гг.", "война 1941–1945") belong to RussianDates; only counted ones are read here.
            val nextWord=rx("^\\s*([а-яё]+)").find(t.substring(m.range.last+1))?.groupValues?.get(1).orEmpty()
            if (unit.isEmpty() && a in 1000..2100 && b in 1000..2100 && !RussianDates.looksCounted(nextWord)) return@replace m.value
            "от ${cardinal(a,Case.GEN)} до ${cardinal(b,Case.GEN)}"+(if (unit.isEmpty()) "" else " "+rangeUnits.getValue(unit))
        }
        val units=mapOf("км" to listOf("километр","километра","километров"),"м" to listOf("метр","метра","метров"),"см" to listOf("сантиметр","сантиметра","сантиметров"),"мм" to listOf("миллиметр","миллиметра","миллиметров"),"кг" to listOf("килограмм","килограмма","килограммов"),"г" to listOf("грамм","грамма","граммов"),"л" to listOf("литр","литра","литров"),"руб." to listOf("рубль","рубля","рублей"),"₽" to listOf("рубль","рубля","рублей"),"$" to listOf("доллар","доллара","долларов"),"€" to listOf("евро","евро","евро"),"%" to listOf("процент","процента","процентов"),"°C" to listOf("градус Цельсия","градуса Цельсия","градусов Цельсия"),"°С" to listOf("градус Цельсия","градуса Цельсия","градусов Цельсия"),"°" to listOf("градус","градуса","градусов"))
        t=rx("(?<![\\p{L}\\d])(-?\\d{1,12}(?:[,.]\\d+)?)\\s*(${units.keys.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }})(?![\\p{L}])").replace(t) { m ->
            val raw=m.groupValues[1]; val unit=units.getValue(m.groupValues[2]); val n=raw.toLongOrNull()
            val case=inferredCase(t.take(m.range.first))
            val stop=m.groupValues[2].endsWith(".") && t.substring(m.range.last+1).trimStart(' ','\t').let { it.isEmpty() || it[0]=='\n' || it[0].isUpperCase() }
            (if(n!=null) cardinal(n,case) else numbers.normalize(raw))+" "+(if(n!=null) unitForm(n,unit,case) else unit[1])+(if(stop) "." else "")
        }
        val letterNames=mapOf('А' to "а",'Б' to "бэ",'В' to "вэ",'Г' to "гэ",'Д' to "дэ",'Е' to "е",'Ё' to "ё",'Ж' to "жэ",'З' to "зэ",'И' to "и",'Й' to "и краткое",'К' to "ка",'Л' to "эль",'М' to "эм",'Н' to "эн",'О' to "о",'П' to "пэ",'Р' to "эр",'С' to "эс",'Т' to "тэ",'У' to "у",'Ф' to "эф",'Х' to "ха",'Ц' to "цэ",'Ч' to "че",'Ш' to "ша",'Щ' to "ща",'Ъ' to "твёрдый знак",'Ы' to "ы",'Ь' to "мягкий знак",'Э' to "э",'Ю' to "ю",'Я' to "я")
        t=acronyms(t)
        // Brackets after the telephone formats above, which use them; the same text in the LLM and offline paths.
        t=BracketReading.apply(t)
        if (!expandNumbers) return t
        // Case-aware ordinary numbers, after compound formats have been resolved.
        t=rx("(?<![\\p{L}\\d.,])(-?\\d{1,12})(?![\\p{L}\\d]|[.,]\\d)").replace(t) { m ->
            val case=inferredCase(t.take(m.range.first),t.substring(m.range.last+1))
            if(case==Case.NOM) {
                val expanded=numbers.prepareForLlm(m.value+t.substring(m.range.last+1))
                val number=expanded.ranges.firstOrNull()?.let { r -> expanded.text.substring(r) } ?: cardinal(m.value.toLong())
                val noun=rx("[а-яё]+").find(t.substring(m.range.last+1).lowercase())?.value.orEmpty()
                when {
                    noun !in setOf("мужчина","юноша","папа","дядя","дедушка") && (noun.endsWith('а') || noun.endsWith('я') || noun in setOf("ночь","дверь","жизнь","смерть","любовь","мышь","площадь","тетрадь","вещь","память","новость","кость")) && number.endsWith("один") -> number.removeSuffix("один")+"одна"
                    noun !in setOf("мужчина","юноша","папа","дядя","дедушка") && (noun.endsWith('а') || noun.endsWith('я') || noun in setOf("ночь","дверь","жизнь","смерть","любовь","мышь","площадь","тетрадь","вещь","память","новость","кость")) && number.endsWith("два") -> number.removeSuffix("два")+"две"
                    noun != "кофе" && (noun.endsWith('о') || noun.endsWith("ие")) && number.endsWith("один") -> number.removeSuffix("один")+"одно"
                    else -> number
                }
            } else cardinal(m.value.toLong(),case)
        }
        return numbers.normalize(t).replace(rx("[ \\t]+")," ").trim()
    }
}
