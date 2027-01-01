package com.brahmadeo.supertonic.tts.books

/** «Нагнетание напряжения»: уровень напряжения каждого места подготовленной книги, 0–3 (0 — спокойно, 1 — тревожно,
 * 2 — страшно / напряжённо, 3 — пик). Ставит LLM при разметке сцен по самому тексту, для любого жанра: тревога в
 * детективе, страх в ужасах, ссора в романе. Ищется окнами слов, как [MoodIndex] (каждое второе слово); хранится
 * отсортированными 8-байтными ключами и уровнем в 1 байт, base64. Плеер по уровню плавно меняет силу музыки. */
class TensionIndex private constructor(private val keys: BookIndexKeys, private val levels: ByteArray,
                                       private val beatKeys: BookIndexKeys = BookIndexKeys(LongArray(0)), private val beatKinds: ByteArray = ByteArray(0)) {

    /** «Удар» в начале абзаца книги: смена места, вход в кульминацию, развязка (музыкальная перебивка). Ищется только
     * по первым словам самого [text] — кусок читалки, начинающийся с этого абзаца; иначе null. */
    fun beat(text: String): Int? =
        if (beatKeys.isEmpty()) null else beat(WordWindows(ReplyIndex.words(text), emptyList()))

    internal fun beat(windows: WordWindows): Int? {
        if (beatKeys.isEmpty()) return null
        val end = minOf(windows.words.size, BEAT_WORDS + WINDOW - 1)
        val count = (end - WINDOW + 1).coerceAtLeast(0)
        val queries = LongArray(count) { windows[it + WINDOW - 1] }
        val match = beatKeys.lookup(queries).firstOrNull { it >= 0 } ?: return null
        return beatKinds[match].toInt()
    }

    /** Уровень [text] после слов [before]: самый частый среди найденных окон; при равенстве — больший (нагнетание
     * важнее), null — ни одного окна не узнано (уровень остаётся прежним). */
    fun find(text: String, before: List<String>): Int? =
        if (keys.isEmpty()) null else find(WordWindows(ReplyIndex.words(text), before))

    internal fun find(windows: WordWindows): Int? {
        if (keys.isEmpty()) return null
        val votes = IntArray(LEVELS)
        var any = false
        for (i in keys.lookup(windows.keys)) {
            if (i >= 0) { votes[levels[i].toInt()]++; any = true }
        }
        if (!any) return null
        var best = 0
        for (l in 1 until LEVELS) if (votes[l] >= votes[best]) best = l
        return best
    }

    val isEmpty get() = keys.isEmpty()
    val beats get() = beatKeys.size

    fun toJson(): org.json.JSONObject {
        val bytes = java.nio.ByteBuffer.allocate(keys.size * 9)
        for (i in keys.indices) { bytes.putLong(keys[i]); bytes.put(levels[i]) }
        val o = org.json.JSONObject().put("index", java.util.Base64.getEncoder().encodeToString(bytes.array()))
        if (beatKeys.isNotEmpty()) {
            val b = java.nio.ByteBuffer.allocate(beatKeys.size * 9)
            for (i in beatKeys.indices) { b.putLong(beatKeys[i]); b.put(beatKinds[i]) }
            o.put("beats", java.util.Base64.getEncoder().encodeToString(b.array()))
        }
        return o
    }

    companion object {
        const val WINDOW = ReplyIndex.WINDOW
        const val LEVELS = 4
        /** Виды «ударов» начала абзаца. */
        const val BEAT_SCENE = 1      // новое место действия
        const val BEAT_PEAK = 2       // вход в кульминацию (напряжение поднялось до 3)
        const val BEAT_INTERLUDE = 3  // развязка после напряжения: музыкальная перебивка
        private const val BEAT_WORDS = 4

        /** Каждый абзац в порядке чтения с его уровнем (null — неизвестен, окна не записываются). */
        class Builder {
            private val window = ArrayDeque<String>()
            private val entries = HashMap<Long, Int>()
            private val beats = HashMap<Long, Int>()
            private var word = 0
            fun add(paragraph: String, level: Int?, beat: Int = 0) {
                if (beat in BEAT_SCENE..BEAT_INTERLUDE) {
                    val w = ReplyIndex.words(paragraph).take(BEAT_WORDS + WINDOW - 1)
                    for (i in 0..w.size - WINDOW) beats.merge(ReplyIndex.key(w.subList(i, i + WINDOW)), beat, ::maxOf)
                }
                for (w in ReplyIndex.words(paragraph)) {
                    window.addLast(w); while (window.size > WINDOW) window.removeFirst()
                    if (word++ % 2 != 0 || window.size < WINDOW || level == null) continue
                    val k = ReplyIndex.key(window)
                    // Одно и то же окно в разных местах книги: берём больший уровень (лучше чуть раньше нагнести).
                    entries.merge(k, level.coerceIn(0, LEVELS - 1), ::maxOf)
                }
            }
            fun build(): TensionIndex {
                val sorted = entries.entries.sortedBy { it.key }
                val b = beats.entries.sortedBy { it.key }
                return TensionIndex(BookIndexKeys(LongArray(sorted.size) { sorted[it].key }), ByteArray(sorted.size) { sorted[it].value.toByte() },
                    BookIndexKeys(LongArray(b.size) { b[it].key }), ByteArray(b.size) { b[it].value.toByte() })
            }
        }

        fun parse(o: org.json.JSONObject): TensionIndex {
            val bytes = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(o.getString("index")))
            require(bytes.remaining() % 9 == 0) { "Некорректная разметка напряжения" }
            val n = bytes.remaining() / 9
            val keys = LongArray(n); val levels = ByteArray(n)
            for (i in 0 until n) {
                keys[i] = bytes.long; levels[i] = bytes.get()
                require(levels[i] in 0 until LEVELS) { "Некорректная разметка напряжения" }
                require(i == 0 || keys[i] > keys[i - 1]) { "Разметка напряжения не упорядочена" }
            }
            val beats = o.optString("beats").takeIf { it.isNotEmpty() }?.let { runCatching {
                val bb = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(it))
                require(bb.remaining() % 9 == 0)
                val n2 = bb.remaining() / 9
                val k = LongArray(n2); val v = ByteArray(n2)
                for (i in 0 until n2) { k[i] = bb.long; v[i] = bb.get(); require(i == 0 || k[i] > k[i - 1]) }
                k to v
            }.getOrNull() }
            return if (beats == null) TensionIndex(BookIndexKeys(keys), levels) else TensionIndex(BookIndexKeys(keys), levels, BookIndexKeys(beats.first), beats.second)
        }

        val EMPTY = TensionIndex(BookIndexKeys(LongArray(0)), ByteArray(0))
    }
}
