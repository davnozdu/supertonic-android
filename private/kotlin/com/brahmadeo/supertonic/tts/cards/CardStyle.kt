package com.brahmadeo.supertonic.tts.cards

/** Форма поздравления, которое пишет нейросеть. */
enum class CardStyle(val key: String, val title: String, internal val said: String, val music: String, internal val task: String) {
    PLAIN("plain", "Обычное", "", "", ""),
    VERSE("verse", "Стихи", "стих|рифм|в стихах", "",
        "3–4 четверостишия. Размер — четырёхстопный хорей («Буря мглою небо кроет») или ямб («Мой дядя самых честных правил»), один на всё стихотворение, строки по 7–9 слогов. Рифмуются первая строка с третьей и вторая с четвёртой либо соседние."),
    DITTY("ditty", "Частушки", "частуш", "fun",
        "4–5 частушек, каждая — отдельное четверостишие в плясовом ритме (хорей, строки по 7–8 слогов). Первые две строки рисуют случай из жизни этого человека. Вторая строка рифмуется с четвёртой, четвёртая — неожиданная смешная развязка. Шутки добрые."),
    RADIO("radio", "Радиопередача", "радио", "",
        "Напиши это как маленькую праздничную радиопередачу на 110–160 слов: позывные, ведущий и ведущая бойко объявляют выпуск «радио» в честь этого человека, шутливая «сводка новостей» или «прогноз погоды» из данных фактов, «заявка» с поздравлением от того, кто просит, весёлое прощание. Новости — только из фактов или явная шутка. Ведущих зовут просто «ведущий» и «ведущая».");
    val rhymed get() = this == VERSE || this == DITTY

    /** Доля четверостиший, в которых рифма слышна. */
    fun rhymes(text: String): Double {
        val blocks = text.replace("\r", "").split(Regex("\\n[ \\t]*\\n+")).map { b -> b.split('\n').map { it.trim() }.filter { l -> l.any { it.isLetter() } } }.flatMap { if (it.size > 4 && it.size % 4 == 0) it.chunked(4) else listOf(it) }
        val four = blocks.filter { it.size == 4 }; if (four.size < 2 || four.size < blocks.size - 1) return 0.0
        return four.count { l -> val e = l.map(::ending); val w = l.map { x -> x.lowercase().filter { it.isLetter() || it == ' ' }.trim().substringAfterLast(' ') }
            w.toSet().size == 4 && (
            e[1] == e[3] && (this == DITTY || e[0] == e[2]) || e[0] == e[1] && e[2] == e[3] || e[0] == e[3] && e[1] == e[2]) }.toDouble() / four.size
    }
    /** Как звучит конец строки: последний гласный и то, что за ним; открытый слог — вместе с согласным. */
    private fun ending(line: String): String {
        val w = line.lowercase().filter { it.isLetter() || it == ' ' }.trim().substringAfterLast(' ').map { when (it) { 'я' -> 'а'; 'ё' -> 'о'; 'ю' -> 'у'; 'ы' -> 'и'; 'е' -> 'э'; else -> it } }.filter { it != 'ь' && it != 'ъ' }.joinToString("")
        val v = w.indexOfLast { it in "аоуиэaeiouyäöü" }; if (v < 0) return w
        val tail = w.substring(v)
        return if (tail.length == 1) w.substring(maxOf(0, v - 1)) else tail.map { when (it) { 'б' -> 'п'; 'д' -> 'т'; 'г' -> 'к'; 'в' -> 'ф'; 'з' -> 'с'; 'ж' -> 'ш'; else -> it } }.joinToString("")
    }

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key?.trim()?.lowercase() } ?: PLAIN
        /** «Поздравь Сашу в стихах», «спой Оле частушки». */
        fun heard(phrase: String) = phrase.lowercase().let { t -> entries.firstOrNull { val said = it.said; said.isNotEmpty() && Regex("(?<!\\p{L})(?:$said)").containsMatchIn(t) } ?: PLAIN }
        /** Четверостишие читается одним дыханием: строки сходятся в абзац, пустая строка делит абзацы. */
        fun flow(text: String) = text.replace("\r", "").split(Regex("\\n[ \\t]*\\n+")).map { b ->
            val lines = b.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
            // Строфы без пустых строк между ними.
            (if (lines.size > 5 && lines.size % 4 == 0) lines.chunked(4) else listOf(lines)).joinToString("\n") { it.joinToString(" ") }
        }.filter { it.isNotBlank() }.joinToString("\n")
    }
}

/** Имя из события календаря: «День рождения: Саша», «Саша – день рождения», «Sasha's birthday». null — это не день рождения. */
internal object CardBirthdayName {
    private val word = Regex("(?:happy\\s+)?birthday|дн(?:ём|ем|я|ю)\\s+рождения|день\\s+рождения|(?<!\\p{L})(?:д\\.?\\s?р\\.?)(?!\\p{L})|geburtstag|narozeniny|день\\s+народження", RegexOption.IGNORE_CASE)
    fun of(title: String, calendar: String): String? {
        if (!word.containsMatchIn(title) && !Regex("birthday|дни рождения|contacts@group", RegexOption.IGNORE_CASE).containsMatchIn(calendar)) return null
        return word.replace(title, " ").replace(Regex("['’]s(?!\\p{L})"), "").replace(Regex("(?<!\\p{L})(?:пользователя|у|of|hat|von|has|a)(?!\\p{L})", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("\\(.*?\\)|\\d+"), " ").replace(Regex("[^\\p{L}\\p{M} .-]"), " ").replace(Regex("\\s+"), " ").trim(' ', '-', '.').take(60).takeIf { n -> n.count { it.isLetter() } > 1 }
    }
}
