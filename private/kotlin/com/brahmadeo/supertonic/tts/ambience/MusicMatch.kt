package com.brahmadeo.supertonic.tts.ambience

/** Music retrieval is separate from sound effects. Unknown mood/instruments are never inferred from poetic titles.
 *
 * Сначала музыка ищется по описанию среди того, что уже есть на телефоне (сгенерированное раньше, музыка других
 * книг, установленный каталог), и только потом — в облаке и генерацией. Поэтому сравнение описаний должно быть
 * смысловым, а не буквальным: «sparse solo piano, slow tempo, neutral and plain, 60 BPM» и «calm solo piano, slow
 * gentle melody, warm and intimate, 70 BPM» — одна и та же музыка для чтения, хотя слова разные. */
internal object MusicMatch {
    private val moods = mapOf(
        "calm" to setOf("calm", "peaceful", "serene", "soothing", "relaxed", "relaxing", "quiet", "still",
            "stillness", "tranquil", "hushed", "meditative"),
        "reflective" to setOf("reflective", "contemplative", "introspective", "thoughtful", "pensive", "wistful", "philosophical"),
        "sad" to setOf("sad", "melancholic", "melancholy", "sorrowful", "mournful", "lonely", "loneliness", "blue"),
        "tragic" to setOf("tragic", "tragedy", "grieving", "grief", "lament", "funeral", "heartbreak", "despair", "elegy", "requiem", "mourning", "tears"),
        "dramatic" to setOf("dramatic", "drama", "emotional", "poignant", "intense", "conflict", "heavy"),
        "nostalgic" to setOf("nostalgic", "nostalgia", "remembering", "memory", "memories", "vintage", "retro"),
        "tense" to setOf("tense", "tension", "suspense", "suspenseful", "uneasy", "unsettled", "anxious", "nervous"),
        "thriller" to setOf("thriller", "intrigue", "spy", "espionage", "stealth", "sneaky", "covert", "conspiracy"),
        "dark" to setOf("dark", "ominous", "sinister", "menacing", "grim", "bleak", "eerie", "foreboding", "dread"),
        "horror" to setOf("horror", "terror", "panic", "creepy", "scary", "frightening", "nightmare", "haunted"),
        "chase" to setOf("chase", "pursuit", "escape", "frantic", "urgent", "rush", "running", "fast"),
        "fight" to setOf("fight", "combat", "action", "struggle", "battle", "war", "aggressive"),
        "comedy" to setOf("comedy", "comedic", "comic", "comical", "funny", "humorous", "silly", "cartoon", "slapstick", "goofy", "clown", "circus", "ragtime"),
        "irony" to setOf("irony", "ironic", "quirky", "mischievous", "cheeky", "witty", "sarcastic", "pizzicato", "sneaky", "tiptoe", "staccato"),
        "playful" to setOf("playful", "whimsical", "bouncy", "lighthearted", "fun", "cheerful", "jaunty"),
        "mysterious" to setOf("mysterious", "mystery", "enigmatic", "arcane", "occult", "mystical", "secret"),
        "noir" to setOf("noir", "detective", "jazz", "jazzy", "smoky", "midnight", "crime", "saxophone", "sax", "blues", "lounge"),
        "happy" to setOf("happy", "joyful", "cheerful", "uplifting", "bright", "hopeful", "festive", "celebration"),
        "adventure" to setOf("adventure", "journey", "travel", "quest", "exploration", "discovery", "wander"),
        "heroic" to setOf("heroic", "triumph", "victory", "courage", "noble", "inspiring", "glory"),
        "epic" to setOf("epic", "cinematic", "grand", "orchestral", "massive", "climactic", "monumental"),
        "fantasy" to setOf("fantasy", "magical", "magic", "fairy", "enchanted", "wonder", "ethereal", "medieval", "celtic", "harp", "lute", "mystic", "elven"),
        "scifi" to setOf("scifi", "space", "cosmic", "futuristic", "cyber", "electronic", "synth", "alien"),
        "waltz" to setOf("waltz", "ballroom", "classical", "salon", "minuet", "baroque", "chamber", "harpsichord", "sonata", "chopin", "strauss"),
        "neutral" to setOf("neutral", "plain", "dry", "muted", "understated", "sober"),
        "tender" to setOf("tender", "gentle", "intimate", "warm", "affectionate", "cozy", "sweet"),
        "romantic" to setOf("romantic", "romance", "love", "passionate", "sensual", "heartfelt"),
        "solemn" to setOf("solemn", "grave", "ceremonial", "sacred", "liturgical", "cathedral", "organ", "church", "hymn"),
        "lively" to setOf("lively", "brisk", "energetic", "upbeat", "bustling", "spirited"),
        "cold" to setOf("cold", "chilly", "frosty", "icy", "ice", "winter", "frozen", "snow", "snowy", "arctic", "glacial", "bleak"))
    /** Противоположные настроения: такая замена испортила бы сцену сильнее, чем новый фрагмент. */
    private val opposites = listOf("happy" to "sad", "happy" to "tragic", "happy" to "dark", "happy" to "horror",
        "calm" to "tense", "calm" to "dark", "calm" to "chase", "calm" to "fight", "calm" to "horror",
        "tender" to "dark", "tender" to "horror", "tender" to "fight", "romantic" to "horror", "romantic" to "comedy",
        "solemn" to "happy", "solemn" to "comedy", "solemn" to "playful", "lively" to "sad", "lively" to "tragic",
        "lively" to "calm", "lively" to "dark", "lively" to "solemn", "cold" to "happy", "cold" to "lively",
        "comedy" to "horror", "comedy" to "dark", "comedy" to "sad", "comedy" to "tragic", "comedy" to "tense",
        "playful" to "horror", "playful" to "tragic", "playful" to "dark", "irony" to "tragic", "irony" to "horror")
    private val instruments = mapOf(
        "piano" to setOf("piano"), "cello" to setOf("cello"), "violin" to setOf("violin"),
        "strings" to setOf("strings", "string"), "guitar" to setOf("guitar"), "flute" to setOf("flute"),
        "synth" to setOf("synth", "synthesizer", "synthesizers"), "drone" to setOf("drone", "drones"),
        "organ" to setOf("organ"), "accordion" to setOf("accordion"),
        "percussion" to setOf("percussion", "drums", "drum", "beats", "beat"))
    private val energy = mapOf("soft" to setOf("soft", "quiet", "gentle", "restrained", "sparse", "minimal"),
        "strong" to setOf("intense", "intensified", "aggressive", "powerful", "energetic"))
    private val tempo = mapOf("slow" to setOf("slow", "unhurried", "adagio"), "fast" to setOf("fast", "rapid", "allegro"))
    private val styles = mapOf("ambient" to setOf("ambient"), "classical" to setOf("classical"),
        "jazz" to setOf("jazz"), "waltz" to setOf("waltz"), "march" to setOf("march"),
        "orchestral" to setOf("orchestral", "orchestra"))
    private fun intensity(text: String) = when {
        "low intensity" in text.lowercase() -> "low"
        Regex("\\b(?:intensified|high intensity)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text) -> "high"
        else -> "normal"
    }
    private val vocals = Regex("\\b(?:vocals?|vocalists?|singing|singers?|choirs?|speech|spoken|voices?|lyrics|rap)\\b", RegexOption.IGNORE_CASE)
    private val vocalNegation = Regex("\\b(?:no|without)\\s+(?:any\\s+)?(?:vocals?|vocalists?|singing|singers?|choirs?|speech|spoken|voices?|lyrics|rap)\\b", RegexOption.IGNORE_CASE)
    private val percussionNegation = Regex("\\b(?:no|without)\\s+(?:any\\s+)?(?:percussion|drums?|beats?)\\b", RegexOption.IGNORE_CASE)
    private val keySignature = Regex("\\b([a-g](?:#|b)?)\\s+(minor|major)\\b", RegexOption.IGNORE_CASE)
    private val bpm = Regex("\\b([3-9][0-9]|1[0-9]{2})\\s*bpm\\b", RegexOption.IGNORE_CASE)
    private fun words(text: String) = Regex("[a-z]+").findAll(text.lowercase()).map { it.value }.toSet()
    private fun groups(text: String, dictionary: Map<String, Set<String>>) = words(text).let { w ->
        dictionary.filterValues { a -> a.any { it in w } }.keys
    }
    fun canonical(prompt: String) = prompt.lowercase().replace("high-fidelity stereo studio recording, crisp clear detailed highs, wide stereo", "")
        .replace(Regex("[^a-z0-9]+"), " ").trim()
    fun exact(request: String, candidate: String) = canonical(request).isNotBlank() && canonical(request) == canonical(candidate)
    fun query(prompt: String): String? {
        val mood = groups(prompt, moods).firstOrNull() ?: return null
        val instrument = groups(percussionNegation.replace(prompt, " "), instruments).firstOrNull() ?: return null
        return "$mood $instrument instrumental music"
    }

    private class Traits(text: String) {
        val clean: String = vocalNegation.replace(text, " ").lowercase()
        val moods: Set<String> = groups(clean, MusicMatch.moods)
        val instruments: Set<String> = groups(percussionNegation.replace(text, " "), MusicMatch.instruments)
        val energy: Set<String> = groups(clean, MusicMatch.energy)
        val tempo: Set<String> = groups(clean, MusicMatch.tempo)
        val styles: Set<String> = groups(clean, MusicMatch.styles)
        val bpm: Int? = MusicMatch.bpm.find(text)?.groupValues?.get(1)?.toIntOrNull()
        val sparse: Boolean = "sparse" in words(text) || "minimal" in words(text)
        val intensity: String = MusicMatch.intensity(text)
        val hasVocals: Boolean = vocals.containsMatchIn(clean) && !vocalNegation.containsMatchIn(text)
    }

    /** Может ли готовый фрагмент заменить запрошенную музыку. Спорные признаки — отказ, а не догадка. */
    fun fits(request: String, candidate: String): Boolean {
        if (candidate.isBlank()) return false
        val r = Traits(request)
        val c = Traits(candidate)
        if (c.hasVocals) return false
        if (c.intensity != r.intensity) return false
        if (opposites.any { (a, b) -> (a in r.moods && b in c.moods) || (b in r.moods && a in c.moods) }) return false
        if (r.instruments.isNotEmpty() && c.instruments.isNotEmpty() && r.instruments.intersect(c.instruments).isEmpty()) return false
        if (r.tempo.isNotEmpty() && c.tempo.isNotEmpty() && r.tempo != c.tempo) return false
        // Явный BPM в запросе — тоже темп: 100 BPM не может звучать «slow tempo».
        r.bpm?.let { rate ->
            val family = if (rate >= 90) "fast" else if (rate <= 72) "slow" else null
            if (family != null && c.tempo.isNotEmpty() && family !in c.tempo) return false
        }
        c.bpm?.let { rate ->
            val family = if (rate >= 90) "fast" else if (rate <= 72) "slow" else null
            if (family != null && r.tempo.isNotEmpty() && family !in r.tempo) return false
        }
        if (r.energy.isNotEmpty() && c.energy.isNotEmpty() && r.energy != c.energy) return false
        if (r.bpm != null && c.bpm != null && kotlin.math.abs(r.bpm - c.bpm) > 12) return false
        if (percussionNegation.containsMatchIn(request) && "percussion" in c.instruments) return false
        // Без настроения в запросе одного инструмента мало: нужны ещё темп/энергия/спарс, иначе лучше сгенерировать.
        return score(request, candidate) >= if (r.moods.isEmpty()) 5 else 4
    }

    /** Насколько близко описание готового фрагмента к запрошенному (0 — ничего общего). */
    fun score(request: String, candidate: String): Int {
        if (candidate.isBlank()) return 0
        val r = Traits(request)
        val c = Traits(candidate)
        if (c.hasVocals) return 0
        var s = 0
        s += 3 * r.instruments.intersect(c.instruments).size
        s += 2 * r.moods.intersect(c.moods).size
        s += 2 * r.styles.intersect(c.styles).size
        s += if (r.tempo.isNotEmpty() && r.tempo == c.tempo) 1 else 0
        s += if (r.energy.isNotEmpty() && r.energy == c.energy) 1 else 0
        s += if (r.bpm != null && c.bpm != null && kotlin.math.abs(r.bpm - c.bpm) <= 5) 1 else 0
        s += if (r.sparse && c.sparse) 1 else 0
        s += if (r.moods.isNotEmpty() && r.moods.all { it in c.moods }) 1 else 0
        return s
    }

    /** Облачный поиск: чужую запись мы не слышим, поэтому здесь по-прежнему строго — настроение, инструмент, темп,
     * тональность и интенсивность должны быть сказаны в описании записи, а не додуманы. Мягкое сравнение по смыслу
     * ([fits]/[score]) применяется только к тому, что уже лежит на телефоне и было проверено раньше. */
    fun matches(request: String, title: String, description: String, tags: List<String>): Boolean {
        val source = "$title $description ${tags.joinToString(" ")}".lowercase()
        val cleanSource = vocalNegation.replace(source, " ")
        if (vocals.containsMatchIn(cleanSource)) return false
        if (!Regex("\\b(?:instrumental|music|soundtrack|composition|score)\\b").containsMatchIn(title.lowercase() + " " + tags.joinToString(" ").lowercase())) return false
        if (!("instrumental" in words(source) || vocalNegation.containsMatchIn(source))) return false
        val requestedMoods = groups(request, moods)
        if (requestedMoods.isEmpty() || requestedMoods != groups(source, moods)) return false
        val requestedInstruments = groups(percussionNegation.replace(request, " "), instruments)
        if (requestedInstruments.isEmpty() || requestedInstruments != groups(percussionNegation.replace(source, " "), instruments)) return false
        if (percussionNegation.containsMatchIn(request) && !percussionNegation.containsMatchIn(source)) return false
        val requestedEnergy = groups(request, energy)
        if (requestedEnergy.isNotEmpty() && requestedEnergy != groups(source, energy)) return false
        val requestedTempo = groups(request, tempo)
        if (requestedTempo.isNotEmpty() && requestedTempo != groups(source, tempo)) return false
        val rate = bpm.find(request)?.groupValues?.get(1)?.toIntOrNull()
        if (rate != null && bpm.find(source)?.groupValues?.get(1)?.toIntOrNull()?.let { kotlin.math.abs(it - rate) <= 3 } != true) return false
        val requestedKey = keySignature.find(request)?.value?.lowercase()
        if (requestedKey != null && requestedKey != keySignature.find(source)?.value?.lowercase()) return false
        val requestedMode = words(request).intersect(setOf("minor", "major"))
        if (requestedMode.isNotEmpty() && requestedMode != words(source).intersect(setOf("minor", "major"))) return false
        val requestedStyle = groups(request, styles)
        if (requestedStyle.isNotEmpty() && requestedStyle != groups(source, styles)) return false
        if ("sparse" in words(request) && "sparse" !in words(source)) return false
        if (intensity(request) != intensity(source)) return false
        return true
    }

    /** Отбор треков для локальной базы темпераментов ([TemperamentBank]): инструментальная музыка без вокала,
     * с совпадением целевого темперамента и без противоречащего настроения. */
    fun fitsTemperament(mood: String, title: String, description: String, tags: List<String>): Boolean {
        val source = "$title $description ${tags.joinToString(" ")}".lowercase()
        val cleanSource = vocalNegation.replace(source, " ")
        if (vocals.containsMatchIn(cleanSource)) return false
        val header = "$title ${tags.joinToString(" ")}".lowercase()
        if (!Regex("\\b(?:instrumental|music|soundtrack|composition|score|loop|melody|piano|strings|cello|guitar|orchestra|ambient)\\b").containsMatchIn(header)) return false
        if (Regex("\\b(?:sfx|foley|speech|dialogue|scream|laugh|footsteps|door|explosion|gunshot)\\b").containsMatchIn(header)) return false
        val found = groups(cleanSource, moods)
        if (mood !in found) return false
        if (opposites.any { (a, b) -> (a == mood && b in found) || (b == mood && a in found) }) return false
        return true
    }

    /** Ярко выраженный эмоциональный темперамент (комедия, ужас, погоня, романтика, грусть, тайна…),
     * который уместен тихим музыкальным слоем поверх звука локации даже при tension == 0. */
    fun isExpressiveMood(name: String): Boolean {
        val low = name.lowercase()
        return Regex("(комед|весел|весёл|ирон|шутл|задор|оживл|ужас|страх|паник|борьб|погон|драк|схватк|интриг|тревог|тайн|мистик|романт|нежн|любов|груст|печал|драм|траг|торжеств|эпик|horror|terror|chase|fight|comedy|funny|playful|tense|suspense|dark|sad|romantic|mystery)").containsMatchIn(low)
    }
}
