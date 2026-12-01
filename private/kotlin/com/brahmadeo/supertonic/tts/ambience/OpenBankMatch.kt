package com.brahmadeo.supertonic.tts.ambience

/** Conservative, Android-free retrieval. An unsuitable recording is worse than generation. */
object OpenBankMatch {
    data class Scene(val id: String, val concepts: Set<String>, val tags: Set<String>,
                     val title: String = "", val seconds: Double = 0.0)
    private val groups = linkedMapOf(
        "car" to setOf("car", "cars", "automobile", "truck", "bus"),
        "forest" to setOf("forest", "woodland", "woods"),
        "river" to setOf("river", "stream", "brook", "creek"),
        "sea" to setOf("sea", "ocean", "beach", "shore", "waves"),
        "street" to setOf("street", "urban", "city", "crossroads", "downtown", "boulevard"),
        "road" to setOf("road", "highway", "motorway"),
        "market" to setOf("market", "marketplace", "bazaar"),
        "restaurant" to setOf("restaurant", "cafe", "cafeteria", "pub", "bar", "tavern"),
        "church" to setOf("church", "cathedral", "chapel"),
        "station" to setOf("station", "railway", "platform"),
        "train" to setOf("train", "subway", "metro"),
        "airport" to setOf("airport", "airfield"),
        "harbor" to setOf("harbor", "harbour", "port", "dock"),
        "office" to setOf("office"), "apartment" to setOf("apartment", "flat"),
        "kitchen" to setOf("kitchen"), "pool" to setOf("pool", "swimming"),
        "farm" to setOf("farm", "barn", "cows", "countryside", "rural", "field"),
        "park" to setOf("park", "garden"), "cave" to setOf("cave", "cavern"),
        "rain" to setOf("rain", "rainfall", "raining", "rainy"),
        "wind" to setOf("wind", "windy"), "birds" to setOf("bird", "birds", "birdsong"),
        "crowd" to setOf("crowd", "crowds", "people", "chatter")
    )
    fun concepts(text: String): Set<String> {
        val tokens = BankText.tokens(text)
        return groups.filterValues { words -> words.any { it in tokens } }.keys
    }

    /** Группы, звучащие под крышей: только они годятся для закрытого места; «farm» — амбар, скотный двор. */
    private val INDOOR_HABITATS = setOf("farm", "apartment", "office", "kitchen", "restaurant", "church", "train", "station")
    /** Only the title identifies the main subject. Description tags describe incidental sounds too. */
    fun habitat(title: String): String? {
        val t = BankText.tokens(title)
        fun has(vararg words: String) = words.any { it in t }
        return when {
            has("passing", "passage", "starts", "departs", "honking", "applause", "halloween", "turbine") -> null
            has("car", "automobile", "truck", "bus") && has("engine", "idling", "idle", "interior", "driving") -> "car"
            has("apartment") || "inside a house" in title.lowercase() -> "apartment"
            has("forest", "forests") -> "forest"
            has("stream", "river", "dam", "waterfall", "cascade") -> "river"
            has("sea", "ocean", "beach", "waves") -> "sea"
            has("market", "flea", "capuchins") -> "market"
            has("restaurant", "bar", "coffee", "cafe") -> "restaurant"
            has("cathedral", "church", "mass", "basilica") -> "church"
            has("station", "gare") -> "station"
            has("metro", "tram", "eurostar", "train", "locomotive") -> "train"
            has("highway", "motorway") || "ring road" in title.lowercase() -> "road"
            has("harbor", "harbour") && !has("gulls", "birds", "swallows") -> "harbor"
            has("garden", "park", "undergrowth") -> "park"
            has("office") -> "office"
            has("kitchen") -> "kitchen"
            has("cave", "cavern") -> "cave"
            has("airport", "airfield") -> "airport"
            has("pool") -> "pool"
            has("barn") && !has("swallows") -> "farm"
            has("countryside", "campaign", "field", "fields", "cornfield") -> "farm"
            has("rain", "thunder") -> "rain"
            has("wind", "whistling") -> "wind"
            has("birds", "bird", "swallows", "crows", "starlings", "gulls") -> "birds"
            has("crowd", "walla", "talks", "discussions") -> "crowd"
            has("street", "crossroads", "crossing", "downtown", "suburb", "pedestrian") ||
                "city center" in title.lowercase() || "paris by night" in title.lowercase() -> "street"
            else -> null
        }
    }

    /** A place under a roof: the recording must be an interior too. «Ветер в траву» и «птицы на поле» не звучат
     * внутри амбара, даже если в описании места упомянуты ветер и ласточки. */
    /** Короче этого запись не принимается на фон: её не хватит даже на один вариант, поиск идёт дальше. */
    const val MIN_SCENE_SECONDS = 8.0

    private val interiorWords = setOf("interior", "indoors", "indoor", "inside", "penthouse", "apartment", "flat",
        "barn", "shed", "woodshed", "stable", "attic", "loft", "cellar", "basement", "bedroom", "room", "corridor", "hallway", "hall",
        "kitchen", "bathroom", "cabin", "cottage", "farmhouse", "house", "home", "church", "chapel", "cathedral", "office", "garage",
        "warehouse", "factory", "hangar", "shop", "store", "tavern", "restaurant", "cafe", "pub", "bar",
        "stairs", "staircase", "stairwell", "lobby", "foyer", "vestibule", "closet", "pantry", "library", "study",
        "nursery", "dining", "living", "lounge", "dormitory", "classroom", "school", "hospital", "prison", "cell",
        "compartment", "carriage", "cockpit")
    private val interiorTitles = setOf("inside", "indoor", "interior", "apartment", "room", "barn", "stable", "house",
        "corridor", "hall", "hallway", "church", "cathedral", "office", "kitchen", "restaurant", "tavern", "garage",
        "train", "metro", "tram", "cabin", "attic", "cellar", "basement", "stairs", "stairwell", "lobby", "shop",
        "studio", "factory")
    private val outdoorTitles = setOf("field", "fields", "forest", "woods", "woodland", "park", "garden", "sea",
        "ocean", "beach", "harbor", "harbour", "street", "road", "rain", "wind", "windy", "birds", "bird", "birdsong",
        "swallows", "crows", "gulls", "starlings", "city", "night", "nocturnal", "countryside", "meadow", "nature",
        "campaign", "river", "stream", "courtyard", "square", "rooftop", "ledge", "balcony", "alley", "crossroads",
        "suburb", "market", "hills", "mountain", "lake")

    /** The recording itself is an interior: the title names a room and no outdoor word contradicts it. */
    fun indoor(title: String): Boolean {
        val t = BankText.tokens(title)
        return t.any { it in interiorTitles } && t.none { it in outdoorTitles }
    }

    /** Амбар и скотный двор: в базе есть их записи («Barn with cows»). */
    private val BARN_WORDS = setOf("barn", "stable", "henhouse", "byre", "cowshed")
    /** Квартира как таковая: в базе есть только городские квартиры, где слышен уличный поток, — их и берём, когда
     * просят именно квартиру. Тихая комната в доме (спальня, гостиная, прихожая, лестница) квартирой не считается:
     * для неё в базе нет комнатного тона, и городской шум вместо неё хуже генерации. */
    private val ROOM_WORDS = setOf("apartment", "flat", "penthouse")
    /** Слова, которые сами не называют место: «inside a wooden barn» — место задаёт barn. */
    private val GENERIC_PLACES = setOf("inside", "interior", "indoors", "indoor")

    private fun ordered(text: String) = text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 }

    /** A bed is a sustained location recording, never a passing vehicle or an incidental tag match. */
    /** Типы комнат и их синонимы: по ним видно, о каком помещении просит описание и о каком рассказывает запись. */
    private val roomWords = linkedMapOf(
        "bedroom" to listOf("bedroom"),
        "living" to listOf("living", "sitting", "lounge", "drawing"),
        "dormitory" to listOf("dormitory"),
        "vehicle" to listOf("cabin", "carriage", "compartment", "cockpit"),
        "stairwell" to listOf("stair", "stairs", "staircase", "stairwell", "step", "steps"),
        "bathroom" to listOf("bathroom", "bath", "shower", "toilet"),
        "kitchen" to listOf("kitchen"),
        "corridor" to listOf("corridor", "hallway", "hall"),
        "cellar" to listOf("cellar", "basement"),
        "attic" to listOf("attic", "loft"),
        "church" to listOf("church", "chapel", "cathedral"),
        "office" to listOf("office", "study"),
        "library" to listOf("library"),
        "entrance" to listOf("entrance", "entry", "doorway", "foyer", "vestibule"),
        "restaurant" to listOf("restaurant", "cafe", "tavern", "pub"),
        "barn" to listOf("barn", "stable", "shed"),
        "garage" to listOf("garage"),
        "classroom" to listOf("classroom", "school"),
        "warehouse" to listOf("warehouse", "factory", "hangar"))

    /** Помещение, о котором просит описание места; null — «просто комната». */
    fun roomOf(prompt: String): String? {
        val words = BankText.tokens(prompt.substringBefore('|').substringBefore(','))
        return roomWords.entries.mapNotNull { (room, synonyms) ->
            words.indexOfFirst { it in synonyms }.takeIf { it >= 0 }?.let { room to it }
        }.minByOrNull { it.second }?.first
    }

    /** Помещения, которые называет сама запись (название и теги). */
    fun roomsNamed(title: String, tags: Collection<String>): Set<String> {
        // The title identifies the recording. Broad incidental tags cannot turn a bedroom into a living room.
        roomOf(title)?.let { return setOf(it) }
        val words = BankText.tokens(tags.joinToString(" "))
        return roomWords.filterValues { synonyms -> synonyms.any { it in words } }.keys
    }

    /** Поисковый запрос в сеть по месту. Погода — не место: «wind at the window» в спальне раньше давал запрос
     * «wind ambience», и комната не находилась никогда. Место определяется первым существительным описания:
     * «empty night street … tall house fronts» — это улица, а не дом. */
    fun sceneQuery(prompt: String): String {
        val location = prompt.substringBefore('|')
        val words = BankText.tokens(location)
        val first = BankText.tokens(location.substringBefore(','))
        if (first.any { it in setOf("car", "automobile", "truck", "bus") })
            return if (first.any { it in setOf("idling", "idle", "stationary") }) "car engine idle" else "car interior driving"
        val interior = interiorLocation(prompt)
        if (interior) {
            val subject = words.firstOrNull { it in interiorWords && it !in GENERIC_PLACES }
            return when (subject) {
                "bedroom" -> "bedroom room tone interior quiet"
                "kitchen" -> "kitchen room tone"
                "office" -> "office room tone"
                "bathroom" -> "bathroom room tone"
                "attic", "loft" -> "attic ambience wind"
                "cellar", "basement" -> "cellar ambience dripping"
                "church", "chapel", "cathedral" -> "church interior ambience"
                "restaurant", "tavern", "cafe", "pub", "bar" -> "restaurant interior ambience"
                "shop", "store" -> "shop interior ambience"
                "library", "study" -> "library ambience quiet"
                "corridor", "hallway", "hall" -> "corridor ambience"
                "stairs", "staircase", "stairwell", "lobby", "foyer", "vestibule" -> "stairwell ambience"
                "apartment", "flat", "house", "home", "cottage", "cabin", "farmhouse", "penthouse" -> "apartment room tone"
                "barn", "shed", "woodshed", "stable" -> "barn interior ambience"
                "garage", "warehouse", "factory", "hangar" -> "empty warehouse ambience"
                "classroom", "school" -> "classroom room tone"
                "hospital", "prison", "cell" -> "empty room tone"
                "nursery", "dining", "living", "lounge", "dormitory" -> "room tone interior quiet"
                else -> when (acousticsOf(prompt)) {
                    "bathroom" -> "bathroom room tone"
                    "corridor" -> "corridor ambience"
                    "stairwell" -> "stairwell ambience"
                    "cave", "tunnel" -> "cave ambience dripping"
                    else -> "room tone interior quiet"
                }
            }
        }
        val weather = setOf("wind", "rain", "thunder", "storm", "birds", "crowd", "snow", "leaves")
        val place = habitat(location)?.takeIf { it !in weather }
            ?: firstConcept(location, exclude = weather)
        val night = words.any { it in setOf("night", "midnight", "nocturnal") }
        val rainy = words.any { it in setOf("rain", "rainfall", "raining", "rainy", "storm") }
        val base = when (place) {
            "street" -> when {
                NO_CARS in prompt -> "cobblestone street horses carriage ambience"
                night -> "quiet street ambience night"
                else -> "city street ambience"
            }
            "forest" -> "forest ambience"
            "river" -> "river ambience"
            "sea" -> "sea waves ambience"
            "train" -> "railway station ambience"
            "station" -> "railway station ambience"
            "church" -> "church interior ambience"
            "restaurant" -> "restaurant interior ambience"
            "office" -> "office room tone"
            "kitchen" -> "kitchen room tone"
            "apartment" -> "apartment room tone"
            "farm" -> "farmyard ambience"
            null -> if ("doorway" in words) "doorway ambience"
                else words.filter { it.length > 3 }.take(4).joinToString(" ") + " ambience"
            else -> "$place ambience"
        }
        return if (rainy && "rain" !in base) "$base rain" else base
    }

    /** Сеть: своей базы комнат у нас нет, поэтому закрытое место принимает запись, у которой в названии и тегах есть
     * комната (room tone, interior, indoor) и нет улицы, машин и природы. Строгие правила базы проверяются первыми:
     * найденное там лучше не перебивать. */
    /** Записи с современным транспортом: в книге без машин (историческая, сказочная) их нельзя ставить фоном. */
    private val MODERN_TRANSPORT = setOf("traffic", "car", "cars", "motor", "engine", "truck", "bus", "highway", "motorway",
        "scooter", "moped", "motorbike", "motorcycle", "honking", "horn", "siren", "airplane", "plane", "helicopter")
    fun modern(c: Scene): Boolean = (c.tags + BankText.tokens(c.title)).any { it in MODERN_TRANSPORT }
    /** Метка в описании места (после «|»): в мире книги нет машин. Так её видят все пути поиска — своя база, найденное
     * раньше, Freesound — без отдельного параметра в каждом. */
    const val NO_CARS = "era:no-cars"
    const val ACOUSTICS_PREFIX = "ac:"

    private fun acousticsOf(prompt: String): String? = prompt.split('|').drop(1)
        .map { it.trim() }.firstOrNull { it.startsWith(ACOUSTICS_PREFIX) }?.removePrefix(ACOUSTICS_PREFIX)?.takeIf { it.isNotEmpty() }

    /** First matching concept in prompt word order (not fixed map order, so "night street, distant car" → "street"). */
    private fun firstConcept(text: String, exclude: Set<String> = emptySet()): String? {
        for (tok in ordered(text)) {
            val hit = groups.entries.firstOrNull { (k, words) -> k !in exclude && tok in words }?.key
            if (hit != null) return hit
        }
        return null
    }

    private val NEG_NOUN = "(?:rain|wind|traffic|birds|birdsong|voices|speech|talking|music|cars|crowd|people)"
    private val NEG_CLAUSE = Regex(
        "\\b(?:no|without)\\s+(?:(?:human|any|audible|background|nearby|distant)\\s+)?$NEG_NOUN(?:(?:\\s*,\\s*|\\s+(?:or|and)\\s+)(?:(?:human|any|audible|background|nearby|distant)\\s+)?$NEG_NOUN)*\\b",
        RegexOption.IGNORE_CASE
    )
    private val NEG_NOUN_RE = Regex("\\b$NEG_NOUN\\b", RegexOption.IGNORE_CASE)

    private fun extractNegated(location: String): Pair<Set<String>, String> {
        val forbidden = NEG_CLAUSE.findAll(location).flatMap { m -> NEG_NOUN_RE.findAll(m.value).map { it.value.lowercase() } }.toSet()
        return forbidden to NEG_CLAUSE.replace(location, " ")
    }

    /** Decide from the place itself, before incidental sounds at the window or in adjoining rooms. */
    private fun interiorLocation(prompt: String): Boolean {
        val words = BankText.tokens(prompt.substringBefore('|').substringBefore(','))
        // A villa terrace and a house porch are open, even when the LLM prefixed them with "Inside".
        if (words.any { it in setOf("terrace", "veranda", "verandah", "porch", "deck", "balcony", "rooftop", "ledge") }) return false
        acousticsOf(prompt)?.let { ac ->
            if (ac == "outdoor") return false
            if (ac in setOf("room", "large_room", "hall", "corridor", "stairwell", "bathroom", "vehicle", "car", "cave", "tunnel")) return true
        }
        val open = setOf("terrace", "veranda", "verandah", "porch", "deck", "balcony", "rooftop", "ledge",
            "street", "square", "plaza", "platform", "courtyard", "yard", "garden", "forest", "field", "shore",
            "outdoor", "outdoors", "exterior", "openair")
        val firstOpen = words.indexOfFirst { it in open }
        val firstRoom = words.indexOfFirst { it in interiorWords && it !in GENERIC_PLACES }
        return firstRoom >= 0 && (firstOpen < 0 || firstRoom < firstOpen)
    }

    private val TRANSITIONS = setOf("start", "starting", "starts", "startup", "ignition", "stop", "stopping", "stops",
        "shutdown", "shutoff", "arrive", "arrives", "arriving", "arrival", "depart", "departs", "departing", "departure",
        "opening", "closing", "slam", "slams", "slamming")

    /** Both the strict and online paths honor explicit exclusions and characteristic audible layers. */
    private fun fitsAtmosphere(prompt: String, c: Scene): Boolean {
        val location = prompt.substringBefore('|').lowercase()
        val (forbidden, positiveLocation) = extractNegated(location)
        val wanted = BankText.tokens(positiveLocation)
        val found = c.tags + BankText.tokens(c.title)
        // Characteristic layers may occur anywhere in the positive description.
        val carWords = setOf("car", "cars", "automobile", "truck", "bus")
        val idle = setOf("idle", "idling", "stationary")
        val driving = setOf("driving", "moving", "accelerating", "acceleration", "motorway", "highway", "80km", "speed")
        val mainCar = habitat(location.substringBefore(',')) == "car"
        val explicitIdle = wanted.any { it in carWords } && wanted.any { it in idle }
        if (mainCar || explicitIdle) {
            if (found.none { it in carWords }) return false
            if (wanted.any { it in idle } && (found.none { it in idle } || found.any { it in driving })) return false
            if (!interiorLocation(prompt) && !mainCar && BankText.tokens(c.title).any { it in setOf("interior", "inside", "cabin") }) return false
        }
        // An action recording stays an action even if its uploader tagged it ambiance/interior.
        val titleWords = BankText.tokens(c.title)
        if (titleWords.any { it in setOf("walking", "footstep", "footsteps", "running", "climbing") } &&
            titleWords.none { it in setOf("crowd", "crowded", "station", "street", "market", "ambience", "atmosphere", "roomtone") }) return false
        // The bed loops for the whole scene: a recording of a one-time change (engine started/stopped, arrival,
        // departure, a door opened or slammed) would repeat that change every loop. Such changes belong to accents.
        if (titleWords.any { it in TRANSITIONS } &&
            titleWords.none { it in setOf("crowd", "crowded", "station", "street", "market", "ambience", "ambiance", "atmosphere", "roomtone") }) return false
        val groups = listOf(
            setOf("voices", "voice", "speech", "speaking", "talking", "conversation", "chatter", "crowd", "people", "murmur"),
            setOf("music", "musicians", "musician", "singing", "choir", "orchestra", "organ"),
            setOf("rain", "rainfall", "rainy", "raining", "thunder", "storm"),
            setOf("traffic", "car", "cars", "truck", "bus"), setOf("bird", "birds", "birdsong", "chirping"),
            setOf("wind", "windy"))
        if (groups.any { group -> forbidden.any { it in group } && found.any { it in group } }) return false
        val humanSounds = groups[0]
        if (interiorLocation(prompt) && wanted.none { it in humanSounds || it in setOf("guests", "crowded") } &&
            found.any { it in humanSounds }) return false
        if (wanted.none { it in groups[1] || it == "piano" } && found.any { it in groups[1] }) return false
        val rainyWords = groups[2]
        if (wanted.any { it in rainyWords } != found.any { it in rainyWords }) return false
        // Dense traffic is a layer of its own: "distant road noise" or a country road is not a city boulevard.
        if (found.any { it in setOf("traffic", "jam", "highway", "motorway", "freeway", "boulevard") } &&
            wanted.none { it in setOf("traffic", "highway", "motorway", "freeway", "boulevard", "street", "city", "urban", "busy") }) return false
        // A recording made inside a vehicle is only a vehicle's bed.
        if (!mainCar && found.any { it in setOf("cockpit", "dashboard") }) return false
        // A market or fair is a crowd place: a few distant voices do not make one.
        if (found.any { it in setOf("market", "marketplace", "bazar", "bazaar", "fair", "fairground") } &&
            wanted.none { it in setOf("market", "marketplace", "bazar", "bazaar", "fair", "fairground", "square", "crowd", "crowded", "festival") }) return false
        val appliances = setOf("fridge", "refrigerator", "ventilation", "airconditioning", "hvac", "fluorescent")
        if (found.any { it in appliances } && wanted.none { it in appliances }) return false
        if (wanted.any { it in setOf("horses", "horse", "carriage") } && found.none { it in setOf("horses", "horse", "carriage", "stable") }) return false
        // A bare room tone cannot stand in for a crowd, concert or burning hearth.
        if (wanted.any { it in setOf("crowded", "crowd", "chatter", "guests", "voices", "murmur") } && found.none { it in groups[0] }) return false
        if (wanted.any { it in setOf("orchestra", "concert", "choir", "piano", "singing") } && found.none { it in groups[1] || it == "piano" }) return false
        if ((wanted.any { it in setOf("fireplace", "hearth") } || ("fire" in wanted && "crackling" in wanted)) &&
            found.none { it in setOf("fire", "fireplace", "hearth", "crackling") }) return false
        return true
    }

    fun scenesOnline(prompt: String, candidates: List<Scene>, historical: Boolean = false): List<String> {
        @Suppress("NAME_SHADOWING") val historical = historical || NO_CARS in prompt
        val compatible = candidates.filter { fitsAtmosphere(prompt, it) }
        val strict = scenes(prompt, compatible, historical)
        if (strict.isNotEmpty()) return strict
        val location = prompt.substringBefore('|')
        val words = BankText.tokens(location)
        // «outside» в описании комнаты — это шум за окном («a distant car passing outside»), а не место действия.
        val interior = interiorLocation(prompt)
        if (!interior) return emptyList()
        val indoorTags = setOf("room", "interior", "indoor", "indoors", "inside", "tone", "atmosphere", "office",
            "apartment", "house", "home", "bedroom", "living", "kitchen", "corridor", "hallway", "quiet")
        val outdoorTags = setOf("street", "traffic", "urban", "road", "cars", "car", "outdoor", "outside", "park",
            "forest", "woods", "field", "birds", "river", "sea", "waves", "wind", "crowd", "construction")
        // Запись должна быть о том же помещении: «Roomtone Bedroom» не становится фоном лестницы или дверного проёма.
        // Обезличенная запись («room tone», «interior») подходит любому помещению.
        val subject = roomOf(prompt)
        return compatible.asSequence()
            .filter { c ->
                val tags = c.tags + BankText.tokens(c.title)
                if (historical && modern(c)) return@filter false
                if (c.seconds < MIN_SCENE_SECONDS || tags.none { it in indoorTags } || tags.any { it in outdoorTags }) return@filter false
                if (tags.any { it in setOf("drone", "synthetic", "synthesized", "synth", "horror", "cinematic", "ominous") }) return@filter false
                val named = roomsNamed(c.title, c.tags)
                val sustained = tags.any { it in setOf("ambience", "ambiance", "ambient", "roomtone", "atmosphere", "room-tone") } ||
                    ("room" in tags && "tone" in tags)
                val indoorEvidence = tags.any { it in interiorWords || it in interiorTitles || it in setOf("roomtone", "room-tone") }
                sustained && indoorEvidence && (named.isEmpty() || named.size == 1 && subject != null && subject in named)
            }
            .sortedByDescending { c -> (c.tags + BankText.tokens(c.title)).count { it in indoorTags } }
            .map { it.id }
            .take(6)
            .toList()
    }

    /** [historical]: в мире книги нет машин (разметка книги): записи с автомобилями не годятся, улица — только с
     * лошадьми и экипажами. 12 ноября, «Идиот»: 177 мест получили парижскую квартиру с машинами за окном. */
    fun scenes(prompt: String, candidates: List<Scene>, historical: Boolean = false): List<String> {
        // The suffix contains separate events. It must not change the location being searched.
        val location = prompt.substringBefore('|')
        val (forbidden, positive) = extractNegated(location)
        val words = BankText.tokens(positive)
        val wanted = concepts(positive).toMutableSet()
        val interior = interiorLocation(prompt)
        val elevatedCity = words.any { it in setOf("penthouse", "skyscraper", "ledge", "balcony", "rooftop") }
        if (elevatedCity) wanted.add("street")
        // Закрытое помещение ищется только среди комнат базы: инцидентное слово («птица на подоконнике»,
        // «ветер в дверь») не превращает спальню в лес, а дровяной сарай — в поле.
        // Место определяет ПЕРВОЕ существительное описания («old farmhouse interior, … a distant barn door» —
        // это дом, а не скотный двор), а не любое упомянутое.
        val subject = if (interior) ordered(positive).firstOrNull { it in interiorWords && it !in GENERIC_PLACES } else null
        val vehicle = words.any { it in setOf("airplane", "plane", "aircraft", "airliner", "jet", "car", "automobile", "bus") }
        val explicitIdleCar = "car" in wanted && words.any { it in setOf("idle", "idling", "stationary") }
        val place = if (explicitIdleCar) "car"
            else firstConcept(positive, exclude = setOf("rain", "wind", "birds", "crowd"))
                ?: (wanted - setOf("rain", "wind", "birds", "crowd")).firstOrNull()
        val primary = when {
            // В салоне самолёта или машины в базе ничего нет: пусть сделает генератор по описанию.
            interior && vehicle -> return emptyList()
            interior && subject != null && subject in BARN_WORDS -> "farm"
            interior && subject != null && subject in ROOM_WORDS -> "apartment"
            interior && subject != null && subject in wanted -> subject
            // Пентхаус/квартира: слышно город за окном, но звук — комнатный.
            interior && ("street" in wanted || "apartment" in wanted) -> "apartment"
            // Закрытое помещение, для которого в базе нет комнаты (спальня, дровяной сарай): лучше сгенерировать,
            // чем играть поле, птиц или ветер в траве.
            interior -> return emptyList()
            elevatedCity -> "street"
            else -> place ?: wanted.firstOrNull()
        } ?: return emptyList()
        // Площадь, перрон, открытая платформа: в базе поезд — это вагон метро или туннель, то есть закрытое
        // помещение. Такое место лучше сгенерировать, чем играть вагон под открытым небом.
        val openAir = words.any { it in setOf("square", "plaza", "platform", "quay", "embankment") }
        if (openAir && primary in setOf("train", "metro", "tunnel")) return emptyList()
        val openWindow = "open" in words && "window" in words
        @Suppress("NAME_SHADOWING")
        val historical = historical || NO_CARS in prompt || words.any { it in setOf("medieval", "carriage", "horses", "nineteenth", "ancient") }
        val night = words.any { it in setOf("night", "midnight", "nocturnal") }
        val day = words.any { it in setOf("morning", "dawn", "daytime") }
        val noVoices = forbidden.any { it in setOf("voices", "speech", "talking", "crowd", "people") } || Regex("(?:no|without)\\s+(?:human\\s+)?(?:voices|speech|talking)", RegexOption.IGNORE_CASE).containsMatchIn(location)
        val noMusic = "music" in forbidden || Regex("(?:no|without)\\s+music", RegexOption.IGNORE_CASE).containsMatchIn(location)
        val ranked = candidates.asSequence().filter { c ->
            val tags = c.tags + BankText.tokens(c.title)
            val rainy = tags.any { it in setOf("rain", "rainy", "rainfall", "raining", "thunder", "storm") }
            val disruptiveUrban = tags.any { it in setOf("frogs", "frog", "toad", "insects", "amphibian", "construction",
                "roadworks", "garbage", "parade", "procession", "victory", "cheerful", "bandas", "batucada",
                "musicians", "musician", "celebration", "dancers", "dancer") }
            val titleWords = BankText.tokens(c.title)
            val outdoor = words.any { it in setOf("outside", "outdoor", "outdoors", "openair") }
            val traffic = tags.any { it in setOf("traffic", "car", "cars", "motor", "truck", "bus", "road") }
            val birdCalls = tags.any { it in setOf("bird", "birds", "birdsong", "chirping", "gulls", "crows") }
            fitsAtmosphere(prompt, c) && c.seconds >= 30.0 && habitat(c.title) == primary &&
                (!interior || indoor(c.title)) &&
                (forbidden.none { it in setOf("traffic", "cars") } || !traffic) &&
                (forbidden.none { it in setOf("birds", "birdsong") } || !birdCalls) &&
                ("wind" !in forbidden || tags.none { it in setOf("wind", "windy") }) &&
                (!outdoor || tags.none { it in setOf("indoor", "indoors", "covered", "interior") }) &&
                (primary != "forest" || "river" in wanted || titleWords.none { it in setOf("river", "stream", "waterfall") }) &&
                (primary != "forest" || words.any { it in setOf("deer", "sika", "rut") } || "rut" !in titleWords) &&
                (!historical || primary != "street" || tags.any { it in setOf("horse", "horses", "carriage") }) &&
                (primary != "apartment" || !openWindow || "closed" !in tags) &&
                (rainy == ("rain" in wanted)) &&
                (primary != "street" || !disruptiveUrban) &&
                (primary != "street" || !(elevatedCity || "traffic" in words) ||
                    tags.any { it in setOf("traffic", "road", "cars", "car", "boulevard") }) &&
                (!historical || !modern(c)) &&
                (!night || (tags.none { it in setOf("morning", "dawn", "daytime", "day") } &&
                    (tags.none { it in setOf("birds", "bird", "birdsong", "chirping") } || tags.any { it in setOf("night", "nocturnal") }))) &&
                (!day || "night" !in tags) &&
                (!noVoices || tags.none { it in setOf("voices", "speech", "conversation", "talking", "crowd") }) &&
                (!noMusic || tags.none { it in setOf("music", "musician", "musicians", "singing", "organ", "choir") })
        }.map { c ->
            // Incidental tags may rank an already valid habitat, never establish that habitat.
            c.id to (c.tags.count { it in words } +
                if (primary == "apartment" && !openWindow && "closed" in BankText.tokens(c.title)) 10 else 0)
        }.sortedWith(compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first }).toList()
        val best = ranked.firstOrNull()?.second ?: return emptyList()
        return ranked.filter { it.second == best }.take(12).map { it.first }
    }
}
