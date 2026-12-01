package com.brahmadeo.supertonic.tts.books

/** Explicit age targets. Unknown is not inferred from a personal name or social title. */
object VoiceAge {
    val labels = linkedMapOf("?" to "Возраст неизвестен", "child" to "Ребёнок · 8–11", "teen" to "Подросток · 13–17",
        "young" to "Молодой · 18–30", "adult" to "Взрослый · 31–50", "mature" to "Зрелый · 51–65", "elderly" to "Пожилой · 66+")
    fun normalize(value: String?) = value?.takeIf { it in labels } ?: "?"
    fun name(voice: String) = BookVoiceRef.parse(voice)?.voice ?: voice
    fun designed(voice: String) = name(voice).startsWith("pack_qvd_")
    /** A pack imported from a file (real narrators): the age word follows the transliterated name. */
    fun imported(voice: String) = name(voice).startsWith("pack_sr_")
    fun age(voice: String): String? {
        val n = name(voice)
        if (n.startsWith("bookv_")) return Regex("_(child|teen|young|adult|mature|elderly|narrator|unknown)$").find(n)?.groupValues?.get(1)?.takeIf { it != "unknown" }
        if (!designed(voice) && !imported(voice)) return null
        Regex("^pack_qvd_[mf][0-9]+_(child|teen|young|adult|mature|elderly|narrator)_").find(n)?.let { return it.groupValues[1] }
        return Regex("[_-](child|teen|young|adult|mature|elderly)[_-]").find(n)?.groupValues?.get(1)
    }
    /** null means unsuitable: a favourite never makes a child sound like an adult. */
    fun rank(characterAge: String, voice: String): Int? {
        val a = age(voice) ?: return null // no age claim: manual selection remains available
        if (a == "narrator") return null
        val target = normalize(characterAge)
        if (target == "?") return if (a == "adult") 0 else null
        if (a == target) return 0
        if (target == "child" || a == "child") return null
        if (target == "teen") return if (a == "young") 3 else null
        if (a == "teen") return null
        if (target == "elderly" || a == "elderly") return null
        return if (a in setOf("young", "adult", "mature")) 3 else null
    }
}
