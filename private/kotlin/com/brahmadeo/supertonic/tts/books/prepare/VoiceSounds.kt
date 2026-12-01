package com.brahmadeo.supertonic.tts.books.prepare

/**
 * Слышимые голосовые звуки, которые облачная разметка иногда пропускает: плач, крик, смех, шёпот, вздох. Слово в тексте
 * названо прямо, поэтому второй запрос к модели не нужен — звук ставится по глаголу, локально и бесплатно.
 *
 * Правило намеренно узкое: только глаголы в тех формах, что перечислены. Отрицание («не заплакал») пропускается:
 * тишина в таком месте правильнее любого звука.
 */
object VoiceSounds {

    /** Формы слова (в нижнем регистре, без знаков по краям) → вид события приложения. */
    private val FORMS: Map<String, List<String>> = mapOf(
        "cry" to listOf(
            "заплакал", "заплакала", "заплакали", "разревелся", "разревелась", "расплакался", "расплакалась",
            "всхлипнул", "всхлипнула", "всхлипывает", "зарыдал", "зарыдала", "рыдает", "рыдал", "рыдала",
            "плачет", "плакал", "плакала", "плачут"
        ),
        "shout" to listOf(
            "закричал", "закричала", "закричали", "крикнул", "крикнула", "вскрикнул", "вскрикнула",
            "заорал", "заорала", "кричит", "завопил", "завопила"
        ),
        "laugh_soft" to listOf(
            "засмеялся", "засмеялась", "рассмеялся", "рассмеялась", "рассмеялись", "хихикнул", "хихикнула",
            "смеётся", "смеется", "захохотал", "захохотала"
        ),
        "whisper" to listOf("прошептал", "прошептала", "шепнул", "шепнула", "шепчет", "шепчут"),
        "sigh" to listOf("вздохнул", "вздохнула", "вздыхает", "вздохнули")
    )

    /** Виды, которые это правило умеет ставить (все есть в списке приложения). */
    val kinds: List<String> get() = FORMS.keys.toList()

    /** Слово без знаков по краям, в нижнем регистре: «Заплакал,» → «заплакал». */
    fun clean(word: String): String = word.lowercase().trim('.', ',', '!', '?', '…', '—', '–', '«', '»', '"', '\'', '(', ')', ';', ':')

    /** Номер слова, где назван звук [kind], или null. Формы сравниваются по началу слова: «заплакал» и «заплакала». */
    fun index(words: List<String>, kind: String): Int? {
        val forms = FORMS[kind] ?: return null
        for ((i, w) in words.withIndex()) {
            val c = clean(w)
            if (c.isEmpty()) continue
            if (forms.any { f -> c == f || (c.length > f.length && c.startsWith(f)) }) {
                if (!negated(words, i)) return i
            }
        }
        return null
    }

    /** Specific cloud voices already cover the generic local fallback at that paragraph. */
    fun family(kind: String): String = when (kind.substringBefore('_')) {
        "laugh", "laughter", "giggle", "chuckle" -> "laugh"
        "cry", "crying", "sob", "sobbing", "weeping" -> "cry"
        "shout", "scream" -> "shout"
        else -> kind.substringBefore('_')
    }

    /** Infer only what Russian grammar states; never use names or the emotion as gender evidence. */
    fun specific(kind: String, words: List<String>, at: Int): String {
        val action = when (kind) { "laugh_soft" -> "laughter"; "shout" -> "scream"; "cry", "sigh" -> kind; else -> return kind }
        val verb = clean(words.getOrNull(at).orEmpty())
        val female = verb.endsWith("ла") || verb.endsWith("лась")
        val male = verb.endsWith("л") || verb.endsWith("лся")
        // Age requires a directly attached subject, not another character elsewhere in the paragraph.
        val before = words.subList(maxOf(0, at - 3), at).map(::clean)
        val subject = before.lastOrNull { it !in setOf("и", "вдруг", "тихо", "громко", "горько", "тяжело", "снова") }
        val speaker = when {
            subject in setOf("ребёнок", "ребенок", "мальчик", "девочка", "дети") -> "child"
            subject in setOf("старуха", "бабушка") && !male -> "elderly_woman"
            subject in setOf("старик", "дедушка") && !female -> "elderly_man"
            female -> "woman"
            male -> "man"
            subject == "она" -> "woman"
            subject == "он" -> "man"
            else -> return kind
        }
        return "${action}_$speaker"
    }

    private val audible = mapOf(
        "laugh" to Regex("смех|смеш[ок]|сме[яеёю]|хохо|хихи|хмык", RegexOption.IGNORE_CASE),
        "cry" to Regex("плак|плач|рыда|всхлип|разрев|ревел|ревёт", RegexOption.IGNORE_CASE),
        "shout" to Regex("крич|крик|визг|взвизг|вопл|завоп|заор|ора[лт]", RegexOption.IGNORE_CASE),
        "sigh" to Regex("вздо[хш]|вздых", RegexOption.IGNORE_CASE),
        "whisper" to Regex("ш[её]п|шепч", RegexOption.IGNORE_CASE))

    /** A smile, pause or tear-stained face alone is not an audible laugh, sigh or crying. */
    fun supported(kind: String, paragraph: String, quote: String): Boolean {
        if (paragraph.none { it in 'А'..'я' || it == 'ё' || it == 'Ё' }) return true
        val pattern = audible[family(kind)] ?: return true
        if (!pattern.containsMatchIn(paragraph)) return false
        if (family(kind) == "laugh" && Regex("улыб", RegexOption.IGNORE_CASE).containsMatchIn(quote) &&
            !pattern.containsMatchIn(quote)) return false
        return true
    }

    /** «не заплакал», «ни разу не плакал»: перед глаголом в пределах двух слов стоит отрицание. */
    fun negated(words: List<String>, at: Int): Boolean {
        for (k in maxOf(0, at - 2) until at) {
            val c = clean(words[k])
            if (c == "не" || c == "ни" || c == "никогда" || c == "больше") return true
        }
        return false
    }
}
