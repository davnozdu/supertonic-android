package com.brahmadeo.supertonic.tts.ambience

/** Constraints survive every retrieval path, including a previously downloaded or generated clip. */
internal object EventRequirements {
    private fun words(text: String) = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.toSet()
    private val female = setOf("female", "woman", "women", "girl", "lady", "grandmother", "grandma")
    private val male = setOf("male", "man", "men", "boy", "guy", "grandfather", "grandpa")
    private val baby = setOf("baby", "babies", "infant", "newborn", "toddler")
    private val elderly = setOf("elderly", "senior", "aged", "grandmother", "grandfather", "grandma", "grandpa")
    private val child = setOf("child", "children", "kid", "kids", "boy", "girl")
    private val vocal = setOf("human", "voice", "vocal", "cry", "crying", "sob", "sobbing", "scream", "screaming",
        "laugh", "laughter", "laughing", "giggle", "giggling", "chuckle", "sigh", "whisper", "groan", "gasp",
        "cough", "sneeze", "panting", "breath", "breathing", "yawn", "humming")
    fun compatible(kind: String, request: String, title: String, tags: Collection<String> = emptyList()): Boolean {
        val wanted = words("${kind.replace('_', ' ')} $request")
        val metadata = "$title ${tags.joinToString(" ")}"
        val nonSpeech = Regex("\\b(?:no|without)[ -]+(?:words|speech)\\b|\\bnon[ -]speech\\b", RegexOption.IGNORE_CASE)
        val found = words(nonSpeech.replace(metadata, " "))
        fun has(set: Set<String>, inWords: Set<String>) = set.any { it in inWords }
        val human = has(vocal, words(kind.replace('_', ' '))) || kind == "baby"
        fun oldVoice(w: Set<String>) = has(elderly, w) || "old" in w && (has(female, w) || has(male, w)) && !has(child, w) && !has(baby, w)
        if (human) {
            if (oldVoice(wanted) && !oldVoice(found)) return false
            if (!oldVoice(wanted) && oldVoice(found)) return false
            if (has(baby, wanted)) { if (!has(baby, found)) return false }
            else if (has(baby, found)) return false
            if (!has(baby, wanted)) {
                if (has(child, wanted) && !has(child, found)) return false
                if (!has(child, wanted) && has(child, found)) return false
            }
            val wantsFemale = has(female, wanted)
            val wantsMale = has(male, wanted)
            // Unknown gender is not evidence of the requested voice; mixed recordings are not a solo voice.
            if (wantsFemale && !wantsMale && (!has(female, found) || has(male, found))) return false
            if (wantsMale && !wantsFemale && (!has(male, found) || has(female, found))) return false
            if (found.any { it in setOf("dog", "cat", "fox", "monster", "zombie", "demon", "creature", "robot", "ghost", "witch", "witchy", "creepy", "demonic") }) return false
            val emotions = listOf(setOf("pain", "painful", "agony", "dying", "death"),
                setOf("fear", "scared", "terror", "frightened"), setOf("happy", "joy", "joyful", "cheerful"),
                setOf("relief", "relieved"))
            val emotion = emotions.indexOfFirst { has(it, wanted) }
            if (emotion >= 0 && emotions.indices.any { it != emotion && has(emotions[it], found) } && !has(emotions[emotion], found)) return false
            if (wanted.any { it in setOf("soft", "quiet", "quietly", "gentle") } && found.any { it in setOf("loud", "loudly", "hysterical") }) return false
            // Vocal reactions must not inject a phrase in a foreign language into the narration.
            val speech = setOf("speech", "spoken", "speaking", "says", "saying", "said", "dialogue", "words",
                "english", "russian", "german", "french", "spanish", "italian", "polish", "czech", "japanese", "chinese")
            if (found.any { it in speech } || title.any { it in "\"«»" }) return false
        }
        if (!human) {
            // Concrete source/action in the book wins over a misleading coarse kind from the cloud.
            val subjects = listOf(setOf("case", "jewelry", "jewellery", "jewel", "casket"), setOf("roof", "roofs", "roofing"),
                setOf("pen", "pencil", "writing"), setOf("hay", "straw"), setOf("foghorn", "lighthouse"))
            for (subject in subjects) if (has(subject, wanted) && !has(subject, found)) return false
            val actions = listOf(setOf("scratch", "scratching", "write", "writing", "scribble", "scribbling"),
                setOf("click", "clicking", "clicks"), setOf("chirp", "chirping", "twitter", "twittering"),
                setOf("flutter", "fluttering", "flap", "flapping"))
            if (wanted.any { it in actions[0] } && found.any { it in actions[1] } && found.none { it in actions[0] }) return false
            if (wanted.any { it in actions[2] } && found.any { it in actions[3] } && found.none { it in actions[2] }) return false
        }
        val distances = listOf(setOf("distant", "far", "muffled"), setOf("close", "near", "nearby"))
        for (i in distances.indices) if (has(distances[i], wanted) && !has(distances[1-i], wanted) && has(distances[1-i], found)) return false
        val materials = listOf(setOf("wood", "wooden", "timber"), setOf("metal", "metallic", "steel", "iron"),
            setOf("glass"), setOf("plastic", "pvc"))
        val material = materials.indexOfFirst { has(it, wanted) }
        if (material >= 0 && materials.indices.any { it != material && has(materials[it], found) } && !has(materials[material], found)) return false
        return true
    }
}
