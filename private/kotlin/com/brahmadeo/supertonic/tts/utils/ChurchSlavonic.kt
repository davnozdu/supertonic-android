package com.brahmadeo.supertonic.tts.utils

/**
 * Ударения церковнославянских слов в цитатах из Евангелия и богослужебных текстов («аще», «иже», «грядет»,
 * «хощет», «быти»). Словарь собрал mr430 (4PDA, тема TeraTTS), из форка TeraTTS 1.59 (GPL-3.0,
 * github.com/9208499-ship-it/teratts-android): формы, что встречались в книгах и звучали неверно; ударения сверены
 * по Евангелию и Апостолу с ударениями (azbyka.ru).
 *
 * У нас текст к этому месту уже размечен (облако, готовая книга, словари), поэтому проход стоит последним и
 * ЗАМЕНЯЕТ ударение: Silero даёт «отвержется», «Мене», «Буди», а восстановление ё — «Твоё», «Грядёт», чего в
 * церковнославянском нет. Чисто церковные слова («аще», «иже», «еси») — всегда; слова, которые есть и в нынешнем
 * языке («мене», «буди», «грядет»), — только во фрагменте, где есть и чисто церковное слово (то есть в цитате).
 */
object ChurchSlavonic {
    private const val LIST = """
сём с+ем
сем с+ем
+аще +аще
+иже +иже
+еже +еже
+яко +яко
+якоже +якоже
никт+оже никт+оже
д+ондеже д+ондеже
ид+еже ид+еже
+имже +имже
+ихже +ихже
ел+ика ел+ика
п+аче п+аче
+оньже +оньже
ес+и ес+и
+убо +убо
соз+ижду соз+ижду
посл+авый посл+авый
посл+авшаго посл+авшаго
привлеч+ет привлеч+ет
в+озмет в+озмет
преслуш+ает преслуш+ает
отв+ержется отв+ержется
х+ощет х+ощет
хощ+у хощ+у
св+яжете св+яжете
разреш+иши разреш+иши
св+язана св+язана
св+язано св+язано
разрешен+о разрешен+о
разрешен+а разрешен+а
отпустит+е отпустит+е
держит+е держит+е
держ+атся держ+атся
отп+устятся отп+устятся
отп+устится отп+устится
небес+ех небес+ех
небес+и небес+и
приим+ите приим+ите
при+емлет при+емлет
при+емлете при+емлете
при+емляй при+емляй
отмет+ается отмет+ается
отмет+аяйся отмет+аяйся
сл+ушаяй сл+ушаяй
гряд+ет гряд+ет
гряд+ый гряд+ый
+имать +имать
воззв+ах воззв+ах
б+ыша б+ыша
+отче +отче
суд+яй суд+яй
мен+е мен+е
свят+ый свят+ый
глаг+олю глаг+олю
б+уди б+уди
+адова +адова
к+амени к+амени
б+ыти б+ыти
прии+дет прии+дет
д+ейте д+ейте
егд+а егд+а
в+елий в+елий
блаж+ени блаж+ени
е+я е+я
ест+е ест+е
+яже +яже
си+е си+е
ит+и ит+и
"""

    private val MODERN = setOf(
        "сём", "сем", "мене", "буди", "держите", "держатся", "отпустите", "грядет", "привлечет",
        "паче", "сие", "адова", "связана", "связано", "разрешено", "разрешена", "свяжете",
        "отпустится", "отпустятся", "отметается", "приемлет", "приемлете",
    )

    private const val ACUTE = '\u0301'

    private val stressed: Map<String, String> by lazy {
        LIST.lineSequence().map { it.trim().split(Regex("\\s+")) }.filter { it.size >= 2 && !it[0].startsWith("#") }
            .associate { it[0].replace("+", "").lowercase() to it[1] }
    }

    private val word = Regex("[А-Яа-яЁё\u0301\u0300]+")

    private fun keyOf(w: String): String? {
        val low = w.replace("\u0301", "").replace("\u0300", "").lowercase()
        return low.takeIf { it in stressed } ?: low.replace('ё', 'е').takeIf { it in stressed }
    }

    /** Форма словаря («+» → U+0301 после гласной), регистр букв — как в тексте. */
    private fun cased(original: String, form: String): String {
        val letters = original.filter { it != ACUTE && it != '\u0300' }
        val sb = StringBuilder(form.length + 1)
        var i = 0; var stress = false
        for (c in form) {
            if (c == '+') { stress = true; continue }
            val o = letters.getOrNull(i++)
            sb.append(if (o != null && o.isUpperCase()) c.uppercaseChar() else c)
            if (stress) { sb.append(ACUTE); stress = false }
        }
        return sb.toString()
    }

    fun apply(text: String): String {
        val found = word.findAll(text).mapNotNull { m -> keyOf(m.value)?.let { m to it } }.toList()
        if (found.isEmpty()) return text
        val church = found.any { (_, k) -> k !in MODERN && k.replace('е', 'ё') !in MODERN }
        if (!church) return text
        val sb = StringBuilder(text.length + 8); var at = 0
        for ((m, k) in found) {
            sb.append(text, at, m.range.first).append(cased(m.value, stressed.getValue(k)))
            at = m.range.last + 1
        }
        return sb.append(text, at, text.length).toString()
    }
}
