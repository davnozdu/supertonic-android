package com.brahmadeo.supertonic.tts.books

/** A reaction's speaker is part of its identity: no shared male/female/child clip. */
internal object HumanEventKinds {
    val all: List<EventKinds.Kind> = buildList {
        val speakers = listOf(
            Triple("man", "мужчина", "an adult man"), Triple("woman", "женщина", "an adult woman"),
            Triple("elderly_man", "дедушка", "an elderly man"), Triple("elderly_woman", "бабушка", "an elderly woman"),
            Triple("child", "ребёнок", "a child"))
        val actions = listOf(
            Triple("laughter", "смех", "laughing naturally"), Triple("cry", "плач", "crying"),
            Triple("sob", "всхлип", "sobbing"), Triple("scream", "крик", "screaming"),
            Triple("sigh", "вздох", "sighing"), Triple("giggle", "хихиканье", "giggling"),
            Triple("chuckle", "смешок", "chuckling"), Triple("gasp", "ахнул", "gasping"),
            Triple("groan", "стон", "groaning"), Triple("cough", "кашель", "coughing"),
            Triple("sneeze", "чихание", "sneezing"), Triple("yawn", "зевок", "yawning"))
        for ((action, hint, sound) in actions) for ((speaker, who, voice) in speakers)
            add(EventKinds.Kind("${action}_$speaker", "$hint: $who", "$voice $sound, a single nonverbal vocal reaction"))
    }
    /** Preserve an explicit speaker even if the cloud returned the old generic key. */
    fun specific(kind: String, sound: String): String {
        val action = when (kind) {
            "laugh", "laughter" -> "laughter"
            "cry", "sob", "scream", "sigh", "giggle", "chuckle", "gasp", "groan", "cough", "sneeze", "yawn" -> kind
            else -> return kind
        }
        val words = Regex("[a-z]+").findAll(sound.lowercase()).map { it.value }.toSet()
        if (words.any { it in setOf("baby", "infant", "newborn") }) return kind
        val female = words.any { it in setOf("woman", "women", "female", "girl", "grandmother", "grandma") }
        val male = words.any { it in setOf("man", "men", "male", "boy", "grandfather", "grandpa") }
        val child = words.any { it in setOf("child", "children", "kid", "boy", "girl") }
        val old = words.any { it in setOf("elderly", "senior", "aged", "grandmother", "grandfather", "grandma", "grandpa") } ||
            "old" in words && (female || male) && !child
        val speaker = when {
            child -> "child"
            female && !male -> if (old) "elderly_woman" else "woman"
            male && !female -> if (old) "elderly_man" else "man"
            else -> return kind
        }
        return "${action}_$speaker"
    }

    const val INSTRUCTION = "ЧЕЛОВЕЧЕСКИЕ РЕАКЦИИ: пол и возраст — часть kind, а не только sound. " +
        "Разделяй мужчину (_man), женщину (_woman), дедушку/пожилого мужчину (_elderly_man), " +
        "бабушку/пожилую женщину (_elderly_woman) и ребёнка (_child). " +
        "Для смеха, плача, всхлипа, крика, вздоха, хихиканья, смешка, аханья, стона, кашля, чихания и зевка " +
        "используй соответствующий ключ с этим суффиксом: laughter_man, cry_woman, sigh_elderly_man, " +
        "giggle_elderly_woman, scream_child. Один пол/возраст НЕЛЬЗЯ объединять с другим в общий kind. " +
        "Пол и возраст бери из текста и контекста персонажа, не угадывай по эмоции. Младенец — cry_baby, не child. " +
        "Если пол/возраст неизвестен, используй общий вид; не придумывай. " +
        "sound явно называет того же носителя: adult man / adult woman / elderly man / elderly woman / child, " +
        "его реакцию и манеру (боль, страх, облегчение, тихо, громко), без слов и фраз. " +
        "Тихий смешок не хохот, плач не крик, вздох не стон; не объединяй различающиеся реакции."
}
