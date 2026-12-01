package com.brahmadeo.supertonic.tts.books

/** Voice genders of the bundled models and the voices of a book: narrator, main characters, «прочие» (pure,
 * unit-tested; see [assign]). */
object BookVoiceAssign {
    private const val MIN_SPEAKER = 2
    private const val MIN_MENTIONS = 30
    private const val PROTAGONISTS = 3
    private val knownGenders = mapOf(
        // All ten Tera reference styles, including English references speaking Russian.
        "ru_m1" to "m", "ru_m5" to "m",
        "ru_f1" to "f", "ru_f2" to "f",
        "aidar" to "m", "eugene" to "m", "kseniya" to "f", "baya" to "f", "xenia" to "f",
        "ru_alexandr" to "m", "ru_bogdan" to "m", "ru_dmitriy" to "m", "ru_gamat" to "m", "ru_igor" to "m",
        "ru_marat" to "m", "ru_roman" to "m", "ru_safarhuja" to "m", "ru_eduard" to "m", "ru_miyau" to "m",
        "ru_onaoy" to "m", "ru_sibday" to "m",
        "ru_aigul" to "f", "ru_albina" to "f", "ru_alfia" to "f", "ru_alfia2" to "f", "ru_ekaterina" to "f",
        "ru_vika" to "f", "ru_karina" to "f", "ru_kejilgan" to "f", "ru_kermen" to "f", "ru_nurgul" to "f",
        "ru_oksana" to "f", "ru_ramilia" to "f", "ru_saida" to "f", "ru_zara" to "f", "ru_zhadyra" to "f",
        "ru_zhazira" to "f", "ru_zinaida" to "f",
        "pack_anton" to "m", "pack_eugene" to "m", "pack_igor" to "m", "pack_kluvin" to "m", "pack_livanov" to "m", "pack_marcus" to "m", "pack_mario" to "m", "pack_maxim" to "m", "pack_pavel" to "m", "pack_stanislav" to "m", "pack_vasko" to "m", "pack_yurski" to "m",
        // Kokoro and Shtorm PocketTTS
        "dima" to "m", "masha" to "f", "sveta" to "f",
        "marius" to "m", "jean" to "m", "javert" to "m", "alba" to "f", "eponine" to "f", "fantine" to "f", "cosette" to "f",
    )

    /** "m", "f" or null when unknown (such a voice is never given to a character). */
    fun gender(voice: String): String? {
        val name = BookVoiceRef.parse(voice)?.voice ?: voice
        // Imported Tera voices: the gender is whatever the user (or the file's metadata) said.
        if (com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.isLibrary(name)) return com.brahmadeo.supertonic.tts.tera.TeraVoiceLibrary.gender(name)
        if (com.brahmadeo.supertonic.tts.tera.TeraCustomVoices.isCustom(name)) return null
        return knownGenders[name] ?: when {
        Regex("(^|_)m\\d").containsMatchIn(name) -> "m"   // Tera: ru_m5
        Regex("(^|_)f\\d").containsMatchIn(name) -> "f"
        else -> null
        }
    }

    /** Voices of one set of characters: [characters] by id, [male]/[female] for the «прочие» (null — none left,
     * the global multi-voice voice is used). */
    data class Assignment(val characters: Map<String, String>, val male: String?, val female: String?)

    /** The narrator reads most of the text, so [author] (the user's narrator voice) is taken first and never given
     * to a character. Then main characters by gender: [manual] choices, hints from the file, free voices. Every
     * voice belongs to ONE character: a voice that is already taken (by a manual choice, a hint or another
     * character) is never given again — the character stays without a personal voice and reads with the «прочие»
     * voice of its gender. The «прочие» take what is left — one voice of each gender is kept for them (unless
     * [ownMale]/[ownFemale] are set), so they never sound like a main character. */
    fun assign(cast: BookPackage.Cast, available: List<String>, author: String, manual: Map<String, String> = emptyMap(),
               ownMale: String? = null, ownFemale: String? = null, genders: Map<String, String?> = emptyMap(),
               exclude: Set<String> = emptySet(), favorites: Set<String> = emptySet(), ageAware: Boolean = false,
               mixAll: Boolean = false): Assignment {
        fun sex(voice: String): String? = if (genders.containsKey(voice)) genders[voice] else gender(voice)
        fun ageFits(age: String, voice: String) = (!ageAware && VoiceAge.age(voice) == null) || VoiceAge.rank(age, voice) != null
        val pool = available.filter { it != author && it != ownMale && it != ownFemale && sex(it) != null && VoiceAge.age(it) != "narrator" && (!ageAware || VoiceAge.age(it) in setOf("child", "teen", "young", "adult", "mature", "elderly")) }
        val spare = mapOf("m" to if (ownMale == null) 1 else 0, "f" to if (ownFemale == null) 1 else 0)
        val limit = listOf("m", "f").associateWith { g -> pool.count { sex(it) == g } - spare.getValue(g) }
        // Один набор на пол: голос принадлежит одному персонажу, повторно его не выдаём. [exclude] — голоса,
        // уже занятые в другой части книги (рассказе сборника): там тоже не повторяем.
        val used = linkedSetOf<String>().apply { addAll(exclude) }
        fun usedOf(g: String) = used.count { sex(it) == g }
        val out = linkedMapOf<String, String>()
        // Запасной голос для «прочих» уже вычтен из limit.
        fun fits(g: String) = usedOf(g) < limit.getValue(g)
        for (ch in cast.characters) manual[ch.id]?.takeIf { it in available }?.let { voice ->
            // Голос уже занят другим персонажем — вторая привязка к нему не действует (иначе двое звучат одинаково).
            if (voice in used) return@let
            out[ch.id] = voice
            used += voice
        }
        // The first characters of the cast are the protagonists (the LLM orders them by importance): their voice is
        // never lost. Then those who speak most: own voices are few and needed most by speakers. A character
        // often mentioned without remarks gets a voice only as a protagonist (historical figures do not speak).
        val leads = cast.characters.take(PROTAGONISTS).map { it.id }.toSet()
        val main = cast.characters.filter { it.id !in out && it.gender in listOf("m", "f") && ((ageAware && it.speaker > 0) || it.speaker >= MIN_SPEAKER ||
                (it.mentions >= MIN_MENTIONS && (it.speaker > 0 || it.id in leads))) }
            .sortedWith(compareBy({ it.id !in leads }, { if (it.id in leads) 0 else -it.speaker }, { -it.mentions }, { it.id }))
        // Hints first, so a free voice never takes a voice another character's hint points to. A hint that is
        // already used by another character is refused — two characters must not sound alike.
        for (ch in main) {
            val hint = ch.voiceHint?.takeIf { !ageAware }?.takeIf { it in pool && sex(it) == ch.gender && it !in used && fits(ch.gender) && ageFits(ch.ageGroup, it) } ?: continue
            out[ch.id] = hint
            used += hint
        }
        for (ch in main) {
            if (ch.id in out) continue
            val voice = pool.filter { it !in used && sex(it) == ch.gender && fits(ch.gender) && ageFits(ch.ageGroup, it) }
                .sortedWith(compareBy<String>({ if (ageAware) VoiceAge.rank(ch.ageGroup, it) ?: 99 else 0 }, { it !in favorites }, { !VoiceAge.imported(it) }))
                .firstOrNull() ?: continue
            out[ch.id] = voice
            used += voice
        }
        // С большим импортированным паком (mixAll): оставшимся ролям (в т.ч. без точного совпадения возраста
        // или эпизодическим) тоже выдаём строго уникальный свободный голос того же пола — никто не повторяется.
        if (mixAll) {
            fun nearAgeRank(target: String, voice: String): Int {
                val a = VoiceAge.age(voice) ?: return 5
                return when (target) {
                    "child", "teen" -> when (a) { "child" -> 0; "teen" -> 1; "young" -> 2; "adult" -> 3; else -> 4 }
                    "young" -> when (a) { "young" -> 0; "adult" -> 1; "teen" -> 2; "mature" -> 3; else -> 4 }
                    "elderly" -> when (a) { "elderly" -> 0; "mature" -> 1; "adult" -> 2; else -> 4 }
                    "mature" -> when (a) { "mature" -> 0; "adult" -> 1; "elderly" -> 2; else -> 3 }
                    else -> when (a) { "adult" -> 0; "young" -> 1; "mature" -> 2; else -> 3 }
                }
            }
            for (ch in cast.characters) {
                if (ch.id in out || ch.gender !in listOf("m", "f")) continue
                if (!fits(ch.gender)) continue
                val voice = pool.filter { it !in used && sex(it) == ch.gender }
                    .sortedWith(compareBy<String>({ nearAgeRank(ch.ageGroup, it) }, { it !in favorites }, { !VoiceAge.imported(it) }))
                    .firstOrNull() ?: continue
                out[ch.id] = voice
                used += voice
            }
        }
        // «Прочие» — взрослые без известного возраста: голос взрослого (31–50), приоритет у импортированного пака.
        fun spareOf(g: String) = pool.filter { sex(it) == g && it !in used && VoiceAge.age(it) !in setOf("child", "teen", "elderly") }
            .sortedWith(compareBy<String>({ if (VoiceAge.age(it) == "adult") 0 else 1 }, { !VoiceAge.imported(it) })).firstOrNull()
        return Assignment(out, ownMale ?: spareOf("m"), ownFemale ?: spareOf("f"))
    }
}
