package com.brahmadeo.supertonic.tts.cards

import org.json.JSONObject

/** Своя база готовых поздравлений: повод, форма, текст с началом и концом. Имени в ней нет, его вписывают в первую строку. Работает без сети. */
internal object CardReady {
    const val FILE = "card_texts.json"
    @Volatile private var all: Map<String, List<String>>? = null
    fun load(json: String): Map<String, List<String>> = JSONObject(json).let { o -> o.keys().asSequence().associateWith { k -> o.getJSONArray(k).let { a -> (0 until a.length()).map(a::getString) } } }
    private fun texts(open: () -> java.io.InputStream) = all ?: load(open().bufferedReader().use { it.readText() }).also { all = it }

    /** Следующее после [shown]; нет стихов на этот повод — то, что есть. null — повод не выбран. */
    fun next(open: () -> java.io.InputStream, occasion: String, style: CardStyle, shown: String): String? = pick(texts(open), occasion, style, shown)
    fun pick(all: Map<String, List<String>>, occasion: String, style: CardStyle, shown: String): String? {
        if (occasion.isEmpty()) return null
        val own = (listOf(style) + CardStyle.entries).firstNotNullOfOrNull { s -> all["$occasion/${s.key}"]?.takeIf { it.isNotEmpty() } } ?: return null
        return own[(own.indexOf(shown) + 1) % own.size]
    }
}
