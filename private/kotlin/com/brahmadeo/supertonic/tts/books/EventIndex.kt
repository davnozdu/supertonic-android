package com.brahmadeo.supertonic.tts.books

/** «Звуки событий»: audible moments the book describes (a door slams, a shot, a horse neighs), each with a short
 * sound. An occurrence is found like [ReplyIndex], by the window of [WINDOW] words where its quote starts, so any cut
 * of the text works; [hit] also says how many words into the reader's text it is (the sound waits for the voice).
 * The same sound in several places is one [Event]. Stored as sorted 8-byte keys + 2-byte event numbers, base64. */
class EventIndex private constructor(private val keys: LongArray, private val values: ShortArray, val events: List<Event>,
                                     /** The English prompt of every kind of action of the book: one clip per kind, played
                                      * at every place the action occurs. Kinds the closed list cannot name are made by the
                                      * second pass and live here with the rest. */
                                     val kinds: Map<String, String> = emptyMap(),
                                     /** Kinds the second pass made up (not in the closed list): their clip is new. */
                                     val custom: Set<String> = emptySet(),
                                     /** The cloud check of ready recordings ([com.brahmadeo.supertonic.tts.books.prepare.EventJudge]):
                                      * kind → ids of the open-bank recordings that sound like it (empty: none does, the
                                      * own clip of the kind or the generator is used). null — the book was not checked. */
                                     val verified: Map<String, List<String>>? = null) {
    fun withVerified(map: Map<String, List<String>>) = EventIndex(keys, values, events, kinds, custom, map)
    /** [id]: e<N> (the file e<N>.m4a of a book marked before kinds were shared); [sound]: the English prompt of the
     * sound; [kind]: the kind of action — one clip serves every occurrence of it. */
    data class Event(val id: String, val sound: String, val kind: String = "",
                     /** «Спектакль»: a sound that accompanies the action (added by the drama pass) — played softly. */
                     val soft: Boolean = false,
                     /** Where it sounds: "" — near, "far" — in the distance, "behind" — behind a wall or a door. */
                     val distance: String = "")
    data class Hit(val event: Event, val word: Int)

    val size get() = keys.size

    /** The first event in [text] after the words [before], or null. */
    fun hit(text: String, before: List<String>): Hit? = hitAll(text, before, 1).firstOrNull()

    /** Every indexed occurrence, in reading order. No default quota per paragraph/utterance. */
    fun hitAll(text: String, before: List<String>, limit: Int = MAX_PER_TEXT): List<Hit> {
        if (keys.isEmpty() || limit <= 0) return emptyList()
        val window = ArrayDeque(before.takeLast(WINDOW - 1))
        val out = ArrayList<Hit>(minOf(limit, 4))
        for ((n, w) in ReplyIndex.words(text).withIndex()) {
            window.addLast(w); while (window.size > WINDOW) window.removeFirst()
            if (window.size < WINDOW) continue
            val i = keys.binarySearch(ReplyIndex.key(window))
            if (i < 0) continue
            val event = events.getOrNull(values[i].toInt()) ?: continue
            out += Hit(event, n)
            if (out.size >= limit) break
        }
        return out
    }

    fun toJson(): org.json.JSONObject {
        val bytes = java.nio.ByteBuffer.allocate(keys.size * 10)
        for (i in keys.indices) { bytes.putLong(keys[i]); bytes.putShort(values[i]) }
        return org.json.JSONObject()
            .put("events", org.json.JSONArray(events.map {
                org.json.JSONObject().put("id", it.id).put("sound", it.sound).apply { if (it.kind.isNotEmpty()) put("kind", it.kind); if (it.soft) put("soft", true); if (it.distance.isNotEmpty()) put("distance", it.distance) }
            }))
            .apply { if (kinds.isNotEmpty()) put("kinds", org.json.JSONObject().also { o -> kinds.forEach { (k, v) -> o.put(k, v) } }) }
            .apply { if (custom.isNotEmpty()) put("custom", org.json.JSONArray(custom.toList())) }
            .apply { verified?.let { v -> put("verified", org.json.JSONObject().also { o -> v.forEach { (k, ids) -> o.put(k, org.json.JSONArray(ids)) } }) } }
            .put("index", java.util.Base64.getEncoder().encodeToString(bytes.array()))
    }

    companion object {
        const val WINDOW = ReplyIndex.WINDOW
        /** No default quota per reader request. Explicit callers such as [hit] may request only the first hit. */
        const val MAX_PER_TEXT = Int.MAX_VALUE
        /** The chapter transition («Переходы между главами»): a book-level sound of its own. */
        const val CHAPTER_ID = "e0"
        /** The clip of an event: one per kind ([kinds] of the book); a book marked before kinds is still read by id. */
        fun fileKey(event: Event): String = if (event.kind.isEmpty()) event.id else "k_" + event.kind
        const val CHAPTER_SOUND = "a soft page turn followed by a gentle low chime, quiet and warm"
        private val ID = Regex("e[0-9]{1,4}")

        /** Exact normalized quote anchor. Unknown or rewritten quotes are refused, never guessed. */
        fun anchorStart(words: List<String>, quote: List<String>): Int? {
            if (words.isEmpty() || quote.isEmpty()) return null
            find(words, quote)?.let { return it }
            return null
        }

        private fun find(words: List<String>, part: List<String>): Int? {
            if (part.isEmpty() || part.size > words.size) return null
            for (s in 0..words.size - part.size) {
                var same = true
                for (i in part.indices) if (words[s + i] != part[i]) { same = false; break }
                if (same) return s
            }
            return null
        }

        /** Feed every paragraph in reading order with its events: (quote, event number). */
        class Builder(private val events: List<Event>, private val kinds: Map<String, String> = emptyMap(),
                      private val custom: Set<String> = emptySet()) {
            private val before = ArrayDeque<String>()
            private val entries = HashMap<Long, Int>()
            fun add(paragraph: String, marks: List<Pair<String, Int>>) {
                val words = ReplyIndex.words(paragraph)
                val full = before.toList() + words
                val p = before.size
                for ((quote, event) in marks) {
                    val q = ReplyIndex.words(quote)
                    if (q.isEmpty()) continue
                    // An unanchored quote is not an event at the paragraph start: refuse it.
                    val start = anchorStart(words, q) ?: continue
                    // The first window that ends inside the quote (its first words with the ones before). Two actions of
                    // one sentence can end in the same window; then the neighbouring window keeps both findable.
                    val first = p + start + minOf(WINDOW - 1, q.size - 1)
                    for (delta in intArrayOf(0, 1, 2, 3, -1, -2)) {
                        val end = first + delta
                        if (end - WINDOW + 1 < 0 || end >= p + words.size) continue
                        if (entries.putIfAbsent(ReplyIndex.key(full.subList(end - WINDOW + 1, end + 1)), event) == null) break
                    }
                }
                for (w in words) { before.addLast(w); while (before.size > WINDOW - 1) before.removeFirst() }
            }
            fun build(): EventIndex {
                val sorted = entries.entries.sortedBy { it.key }
                return EventIndex(LongArray(sorted.size) { sorted[it].key }, ShortArray(sorted.size) { sorted[it].value.toShort() }, events, kinds, custom)
            }
        }

        fun parse(o: org.json.JSONObject): EventIndex {
            val list = o.getJSONArray("events")
            val events = (0 until list.length()).map { list.getJSONObject(it) }.map {
                val id = it.getString("id")
                require(ID.matches(id) && id != CHAPTER_ID) { "Некорректный идентификатор события: $id" }
                Event(id, it.getString("sound"), it.optString("kind").takeIf { k -> k.isNotEmpty() && EventKinds.KEY.matches(k) }.orEmpty(), it.optBoolean("soft"), it.optString("distance").takeIf { d -> d == "far" || d == "behind" }.orEmpty())
            }
            require(events.size <= Short.MAX_VALUE && events.map { it.id }.distinct().size == events.size) { "События повторяются" }
            val bytes = java.nio.ByteBuffer.wrap(java.util.Base64.getDecoder().decode(o.getString("index")))
            require(bytes.remaining() % 10 == 0) { "Некорректная разметка событий" }
            val n = bytes.remaining() / 10
            val keys = LongArray(n); val values = ShortArray(n)
            for (i in 0 until n) {
                keys[i] = bytes.long; values[i] = bytes.short
                require(values[i] in 0 until events.size) { "Некорректная разметка событий" }
                require(i == 0 || keys[i] > keys[i - 1]) { "Разметка событий не упорядочена" }
            }
            val kinds = o.optJSONObject("kinds")?.let { k -> k.keys().asSequence().filter { EventKinds.KEY.matches(it) }.associateWith { k.getString(it) } }.orEmpty()
            val custom = o.optJSONArray("custom")?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }.orEmpty()
            val verified = o.optJSONObject("verified")?.let { v -> v.keys().asSequence().filter { EventKinds.KEY.matches(it) }
                .associateWith { k -> v.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty() } }
            return EventIndex(keys, values, events, kinds, custom, verified)
        }

        val EMPTY = EventIndex(LongArray(0), ShortArray(0), emptyList())
    }
}
