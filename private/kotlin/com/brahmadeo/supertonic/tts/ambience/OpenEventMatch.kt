package com.brahmadeo.supertonic.tts.ambience

/** Audited corrections to v1 metadata. Exact kinds only: a similar word is not the same action. */
object OpenEventMatch {
    private val replacements = mapOf(
        "wine" to emptySet(), // Bottle clink is not pouring wine.
        "horn" to emptySet(), // Generic horns cannot stand in for the legacy hunting-horn event.
        "bird" to emptySet(), // A nestling calling is not wing flutter.
        "typewriter" to emptySet(), // Space key and carriage bell are not typing.
        "door_grind" to emptySet(), // A creaking doorknob is not a heavy door forced open.
        "box_open" to emptySet(), // Metal box is not the legacy wooden box.
        "coin" to emptySet(), // A spinning coin is not counting coins.
        "sneeze" to emptySet(), // Female sneezing is not the legacy male sneeze.
        "saw" to setOf("0016", "0559"), // Hand saw, never motorized saws.
        "clock" to setOf("0007", "1567"),
        "clock_tick" to setOf("0007", "1567"),
        "computer_beeps" to emptySet(), // Truck reversing alarms, despite "made on computer" in description.
        "fishing_reel" to emptySet(), // Plastic toy, not a working fishing reel.
        "flies" to emptySet(), // Cockchafer, not a fly.
        "pig" to emptySet(), // Human vocal imitation, not an animal recording.
        "pistol_shot" to setOf("0438"), // 2854 is a shotgun, despite its translated title.
        "rifle_shot" to setOf("0397"),
        "shotgun_shot" to setOf("2854"),
        "gunshot" to setOf("0397", "0437", "0438"),
        "gun_cock" to setOf("1986", "1992", "1993"), // Disarming is a different action.
        "children_play" to emptySet(), // Screaming remains available as scream_child.
        "door_slide" to setOf("0336"),
        "chair" to setOf("0666"), // Moving a chair, not sitting down or standing up.
        "paper" to setOf("1250"),
        "match_strike" to setOf("1271"),
        "electric_switch" to setOf("0052"),
        "sigh" to setOf("1404", "1405")
    )
    private val aliases = mapOf(
        "phone_ring" to "phone", "phone_ringing" to "phone", "telephone_ring" to "phone",
        "ring_phone" to "phone", "opening_door" to "door_open", "closing_door" to "door_close",
        "creaking_door" to "door_creak", "door_bang" to "door_slam", "page_flip" to "page_turn",
        "glass_clinking" to "glass_clink", "gun_shot" to "gunshot", "crying_baby" to "cry_baby",
        "crying_child" to "cry_child", "coughing" to "cough", "footsteps_on_wood" to "footsteps_wood", "kissing" to "kiss"
    )
    /** Канонический вид действия (синонимы LLM → ключ базы). */
    fun canonical(kind: String): String = aliases[kind] ?: kind

    fun matches(kind: String, id: String, catalogKinds: Set<String>): Boolean {
        val key = canonical(kind)
        if (id.startsWith("fs-")) return key in catalogKinds // independently checked Freesound object/action metadata
        return replacements[key]?.let { id in it } ?: (key in catalogKinds)
    }

    /** Голос события — по описанию из книги: «плач девочки» не «плач младенца», а «крик мальчика» не «визг
     * женщины». В базе эти случаи — разные виды (cry_baby / cry_child / cry_woman / cry_man), а у общего вида
     * «cry» своей записи нет, и раньше подставлялся первый попавшийся детский плач. */
    fun preferred(kind: String, prompt: String): List<String> {
        val key = canonical(kind)
        val p = " ${prompt.lowercase()} "
        fun any(vararg w: String) = w.any { p.contains(it) }
        val baby = any(" baby", " infant", " newborn", " младенец")
        val child = any(" child", " kid", " boy", " girl", " children")
        val female = any(" girl", " woman", " female", " she ", " her ", " девочк", " девушк", " женщи")
        val male = any(" boy", " man ", " male", " his ", " him ", " мальчик", " мужчин")
        fun byAge(base: String, woman: String, man: String) = when {
            baby -> listOf(base + "_baby")
            child && female -> listOf(base + "_child")
            child && male -> listOf(base + "_child")
            child -> listOf(base + "_child")
            female -> listOf(woman, base + "_woman", base)
            male -> listOf(man, base + "_man", base)
            else -> listOf(base)
        }.distinct()
        return when (key) {
            "cry" -> byAge("cry", "cry_woman", "cry_man")
            "scream" -> byAge("scream", "scream_woman", "scream_man")
            "sob" -> byAge("sob", "sobbing", "sob_muffled")
            "whisper" -> when { female -> listOf("whisper_female", "whisper"); male -> listOf("whisper_male", "whisper"); else -> listOf("whisper") }
            "phone" -> when {
                !any(" ring", " ringing", " ringtone") && (any(" busy") || (any(" short") && any(" beep"))) -> listOf("phone_busy")
                !any(" ring", " ringing", " ringtone") && any(" dial tone", " dialtone", " beep") -> listOf("phone_tone")
                else -> listOf("phone")
            }
            else -> listOf(key)
        }
    }

    /** События вида [kind], подходящие [prompt], в порядке предпочтения (первый вид с записями выигрывает). */
    fun eventsFor(kind: String, prompt: String, catalogKinds: Set<String>): List<String> =
        preferred(kind, prompt).filter { it in catalogKinds }.ifEmpty { listOfNotNull(base(kind)?.takeIf { it in catalogKinds }) }

    /** Qualifiers that say where or how loudly an action happens, not what sounds: a kiss on the cheek is a kiss,
     * a soft knock is a knock. Voice (woman, child, elderly…) and material (wood, stone, metal…) are never dropped. */
    private val neutralQualifiers = setOf("cheek", "hand", "lips", "forehead", "neck", "soft", "softly", "gentle", "quiet",
        "loud", "short", "long", "distant", "far", "near", "close", "single", "double", "quick", "slow", "light", "brief")

    /** The general kind of a qualified one ("kiss_cheek" -> "kiss"), when only neutral qualifiers were added. */
    fun base(kind: String): String? {
        val parts = canonical(kind).split('_')
        if (parts.size < 2) return null
        var n = parts.size
        while (n > 1 && parts[n - 1] in neutralQualifiers) n--
        return if (n == parts.size) null else parts.take(n).joinToString("_")
    }
}
