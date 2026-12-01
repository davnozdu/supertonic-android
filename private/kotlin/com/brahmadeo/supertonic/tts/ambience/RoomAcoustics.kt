package com.brahmadeo.supertonic.tts.ambience

/** Какая акустика у места: сколько слышно эха у голоса. Источник — та же опись места, что и у фонового звука:
 * разметка книги (outdoor, room, large_room, hall, bathroom, vehicle, car, stairwell, corridor, cave, tunnel),
 * затем название места, затем английское описание места для генератора. Комната не должна звучать сухо как улица,
 * а подвал и церковь — без эха; акустика берётся по месту и держится, пока герой в нём. Правила только по словам
 * места, без имён книг. */
object RoomAcoustics {
    /** Помещения с эхом и открытый воздух — раньше жилых комнат: «лестница» содержит «лес», «площадка» — «площадь»,
     * а «двор-колодец» — не подземный колодец. */
    private val PLACE_WORDS = listOf(
        "tunnel" to setOf("туннел", "тоннел", "подземн", "переход", "tunnel", "underpass"),
        "cave" to setOf("подвал", "погреб", "пещер", "склеп", "подземель", "cave", "cellar", "basement", "crypt"),
        "stairwell" to setOf("лестниц", "подъезд", "клетк", "stair"),
        "bathroom" to setOf("ванн", "душ", "туалет", "уборн", "bathroom", "shower", "toilet"),
        "vehicle" to setOf("карет", "вагон", "купе", "лифт", "кают", "carriage", "coach", "train", "cabin"),
        "car" to setOf("машин", "автомоб", "автобус", "грузовик", "такси", "car", "bus", "truck", "taxi"),
        "outdoor" to setOf("улиц", "двор", "площад", "перрон", "платформ", "насып", "мост", "берег", "палуб", "крыльц",
            "бульвар", "перекрёст", "перекрест", "сад", "парк", "лес", "пол", "дорож", "street", "yard", "square", "platform",
            "porch", "deck", "bridge", "forest", "field", "shore", "park", "road"),
        "corridor" to setOf("коридор", "галере", "проход", "прихож", "сени", "corridor", "hallway", "passage"),
        "hall" to setOf("собор", "церк", "храм", "вокзал", "зал", "театр", "склад", "church", "cathedral", "hall", "theatre"),
        "large_room" to setOf("гостин", "трактир", "бар", "ресторан", "кафе", "магазин", "класс", "столов", "hotel", "tavern",
            "restaurant", "cafe", "shop", "classroom"),
        "room" to setOf("комнат", "спальн", "кабинет", "контор", "будк", "чердак", "мансард", "квартир", "room", "bedroom",
            "office", "study", "attic", "flat", "apartment"))

    /** Английское описание места для генератора: те же понятия, что видит база звуков, — церковь и подвал гулкие,
     * улица сухая. Закрытые помещения проверяются раньше открытого воздуха: в комнате бывает «a distant car»,
     * но эха от этого нет. */
    private val SOUND_WORDS = listOf(
        "tunnel" to setOf("tunnel", "underpass", "metro car", "subway car"),
        "cave" to setOf("crypt", "cellar", "basement", "cave", "catacomb", "dungeon"),
        "hall" to setOf("church", "cathedral", "chapel", "temple", "monastery", "concert hall", "ballroom", "theatre",
            "theater", "auditorium", "large hall", "warehouse"),
        "bathroom" to setOf("bathroom", "shower", "tiled room", "washroom"),
        "stairwell" to setOf("stairwell", "staircase", "stairs"),
        "corridor" to setOf("corridor", "hallway", "passage", "gallery", "vestibule", "entrance hall"),
        "vehicle" to setOf("train carriage", "compartment", "coach interior", "carriage", "elevator", "cabin"),
        "car" to setOf("car interior", "inside a car", "inside the car", "truck cabin", "bus interior"),
        "large_room" to setOf("restaurant", "cafe", "tavern", "bar room", "hotel lobby", "lobby", "shop", "classroom",
            "dining hall", "large room", "office hall"),
        "room" to setOf("room tone", "bedroom", "living room", "office", "study", "attic", "kitchen", "apartment",
            "flat interior", "inside a house", "quiet room"),
        "outdoor" to setOf("street", "outdoor", "outside", "open sky", "square", "park", "forest", "field",
            "shore", "seashore", "bridge", "platform", "courtyard", "porch", "pavement", "boulevard", "railway"))

    /** Значение разметки, если оно известно; иначе — по названию места; неизвестное название считается улицей. */
    fun of(acoustics: String, place: String, known: Set<String>): String {
        val given = acoustics.trim().lowercase().replace(' ', '_').replace('-', '_')
        if (given.isNotEmpty() && (given in known || given == "outdoor")) return given
        return guess(place) ?: "outdoor"
    }

    /** Полный порядок: разметка книги → название места → английское описание места → сухо, как на улице. */
    fun ofLocation(acoustics: String, place: String, sound: String, known: Set<String>): String {
        val given = acoustics.trim().lowercase().replace(' ', '_').replace('-', '_')
        if (given.isNotEmpty() && (given in known || given == "outdoor")) return given
        return guess(place) ?: fromSound(sound) ?: "outdoor"
    }

    /** Акустика по названию места; null — если в названии нет знакомых слов. */
    fun guess(place: String): String? {
        val text = place.lowercase()
        for ((room, words) in PLACE_WORDS) if (words.any { it in text }) return room
        return null
    }

    /** Акустика по английскому описанию места (из него же выбирается запись базы звуков); null — если непонятно. */
    fun fromSound(sound: String): String? {
        val text = sound.lowercase()
        for ((room, words) in SOUND_WORDS) if (words.any { it in text }) return room
        return null
    }
}
