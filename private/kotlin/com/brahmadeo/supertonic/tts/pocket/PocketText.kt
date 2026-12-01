package com.brahmadeo.supertonic.tts.pocket

internal object PocketText {
    /** Shtorm was trained with combining acute, whereas the common preparation uses + before vowels. */
    fun prepare(input: String): String = shortStress(Regex("\\+([аеёиоуыэюяАЕЁИОУЫЭЮЯ])").replace(
        com.brahmadeo.supertonic.tts.utils.BookTextSpacing.normalize(input)) { "${it.groupValues[1]}\u0301" }
        .replace(Regex("[\\t\\r\\n ]+")," ").trim())

    private const val VOWELS = "аеёиоуыэюяАЕЁИОУЫЭЮЯ"
    private val WORD = Regex("[А-Яа-яЁё\u0301]+")
    /** Служебные слова (в речи безударны) и местоимения (с ударением Shtorm их теряет: «— Я, — был ответ» без «я»). */
    private val UNSTRESSED = ("в во на над надо под подо о об обо от ото до из изо за с со к ко по при про без для у " +
        "и а но да или ли же ж бы б не ни чтоб ведь вот уж лишь " +
        "я ты он она оно мы вы они его её ее их ей ему им нам вам нас вас мне меня тебя тебе себя").split(' ').toSet()
    const val SHORT_WORDS = 5

    /** Ударение в односложных словах короткой реплики (до [SHORT_WORDS] слов). Shtorm обучен на тексте с ударением
     * везде, а словари ставят его только в многосложных: без него короткие слова сливаются — «— Так дашь?» звучало
     * «Тогда же». В длинной фразе контекста хватает, а ударение на каждом коротком слове делает речь рубленой
     * (замер: «Вот так и жил он с ней весь год» 2,1 → 3,0 с), поэтому только в коротких. Ё уже несёт ударение. */
    fun shortStress(text: String): String {
        if (WORD.findAll(text).count() > SHORT_WORDS) return text
        return WORD.replace(text) { m ->
            val w = m.value
            if ('\u0301' in w || 'ё' in w || 'Ё' in w || w.lowercase() in UNSTRESSED) return@replace w
            val vowels = w.indices.filter { w[it] in VOWELS }
            if (vowels.size != 1) w else w.substring(0, vowels[0] + 1) + '\u0301' + w.substring(vowels[0] + 1)
        }
    }
    fun modelPrompt(chunk: String): String =
        if (chunk.lastOrNull()?.let { it.isLetterOrDigit() || it == '\u0301' } == true) "$chunk." else chunk
    fun chunks(input: String, limit: Int = 180): List<String> {
        require(limit>=32)
        val chunks=mutableListOf<String>()
        var rest=prepare(input)
        while(rest.length>limit) {
            val punctuation=(0 until limit).lastOrNull { rest[it] in ".!?;:,…" && it>=limit/3 }
            var end=punctuation?.plus(1) ?: rest.lastIndexOf(' ',limit).takeIf { it>0 } ?: limit
            if(end<rest.length && rest[end]=='\u0301') end++
            chunks.add(rest.substring(0,end).trim())
            rest=rest.substring(end).trimStart()
        }
        if(rest.isNotEmpty()) chunks.add(rest)
        return chunks
    }
}
