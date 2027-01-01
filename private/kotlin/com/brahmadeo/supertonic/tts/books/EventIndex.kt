package com.brahmadeo.supertonic.tts.books

/** «Звуки событий»: audible moments the book describes (a door slams, a shot, a horse neighs), each with a short
 * sound. A window of up to [WINDOW] words identifies the occurrence and an offset locates the start of the quote.
 * The same sound in several places is one [Event]. Sorted 8-byte keys and 2-byte event numbers keep the original
 * binary layout. New indexes carry the signed word offsets in a separate byte array. */
class EventIndex private constructor(private val keys: BookIndexKeys, private val values: ShortArray, val events: List<Event>,
                                     /** The English prompt of every kind of action of the book: one clip per kind, played
                                      * at every place the action occurs. Kinds the closed list cannot name are made by the
                                      * second pass and live here with the rest. */
                                     val kinds: Map<String, String> = emptyMap(),
                                     /** Kinds the second pass made up (not in the closed list): their clip is new. */
                                     val custom: Set<String> = emptySet(),
                                     /** The cloud check of ready recordings ([com.brahmadeo.supertonic.tts.books.prepare.EventJudge]):
                                      * kind → ids of the open-bank recordings that sound like it (empty: none does, the
                                      * own clip of the kind or the generator is used). null — the book was not checked. */
                                     val verified: Map<String, List<String>>? = null,
                                     private val offsets: ByteArray? = null) {
    fun withVerified(map: Map<String, List<String>>) = EventIndex(keys, values, events, kinds, custom, map, offsets)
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
    fun hitAll(text: String, before: List<String>, limit: Int = MAX_PER_TEXT): List<Hit> =
        if (keys.isEmpty() || limit <= 0) emptyList() else hitAll(WordWindows(ReplyIndex.words(text), before), limit)

    internal fun hitAll(windows: WordWindows, limit: Int = MAX_PER_TEXT): List<Hit> {
        if (keys.isEmpty() || limit <= 0) return emptyList()
        val out = ArrayList<Hit>(minOf(limit, 4))
        val fullMatches = keys.lookup(windows.keys)
        for (n in windows.words.indices) {
            val i = if (n >= windows.firstFull) fullMatches[n - windows.firstFull] else {
                if (!windows.noHistory || offsets == null) continue
                keys.binarySearch(shortKey(windows.words.subList(0, n + 1)))
            }
            if (i < 0) continue
            val event = events.getOrNull(values[i].toInt()) ?: continue
            out += Hit(event, (n + (offsets?.get(i)?.toInt() ?: 0)).coerceAtLeast(0))
            if (offsets == null && out.size >= limit) break
        }
        return if (offsets == null) out else out.sortedBy { it.word }.take(limit)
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
            .apply { offsets?.let { put("offsets", java.util.Base64.getEncoder().encodeToString(it)) } }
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
            if (words.size >= 32) {
                val match = NativeBookIndex.uniqueQuote(words.joinToString(" ").toCharArray(), quote.joinToString(" ").toCharArray())
                if (match != null) return match.takeIf { it >= 0 }
            }
            return find(words, quote)
        }

        private fun shortKey(window: Collection<String>) = BookFingerprint.hash("\u0001event " + window.joinToString(" "))

        private fun find(words: List<String>, part: List<String>): Int? {
            if (part.isEmpty() || part.size > words.size) return null
            var found: Int? = null
            for (s in 0..words.size - part.size) {
                var same = true
                for (i in part.indices) if (words[s + i] != part[i]) { same = false; break }
                if (same) {
                    if (found != null) return null
                    found = s
                }
            }
            return found
        }

        /** Feed every paragraph in reading order with its events: (quote, event number). */
        class Builder(private val events: List<Event>, private val kinds: Map<String, String> = emptyMap(),
                      private val custom: Set<String> = emptySet()) {
            private data class Candidate(val key: Long, val offset: Int)
            private data class Mark(val event: Int, val candidates: List<Candidate>)
            private val before = ArrayDeque<String>()
            private val paragraphs = ArrayList<String>()
            private val pending = ArrayList<Mark>()

            private fun key(words: List<String>, end: Int): Long {
                val window = words.subList(maxOf(0, end - WINDOW + 1), end + 1)
                return if (window.size == WINDOW) ReplyIndex.key(window) else shortKey(window)
            }

            private fun remember(history: ArrayDeque<String>, words: List<String>) {
                for (w in words.takeLast(WINDOW - 1)) {
                    history.addLast(w)
                    while (history.size > WINDOW - 1) history.removeFirst()
                }
            }

            fun add(paragraph: String, marks: List<Pair<String, Int>>) {
                if (events.isEmpty()) return
                paragraphs += paragraph
                val words = ReplyIndex.words(paragraph)
                val full = before.toList() + words
                val p = before.size
                for ((quote, event) in marks) {
                    val start = anchorStart(words, ReplyIndex.words(quote)) ?: continue
                    val anchor = p + start
                    val first = maxOf(anchor, minOf(WINDOW - 1, full.lastIndex))
                    val candidates = listOf(0, 1, 2, 3, -1, -2).mapNotNull { delta ->
                        val end = first + delta
                        if (end !in p until full.size || end < anchor) null
                        else Candidate(key(full, end), anchor - end)
                    }
                    pending += Mark(event, candidates)
                }
                remember(before, words)
            }

            fun build(): EventIndex {
                // Count only candidate windows. The temporary memory follows the number of marks.
                val counts = HashMap<Long, Int>()
                for (mark in pending) for (candidate in mark.candidates) counts[candidate.key] = 0
                if (counts.isEmpty()) return EventIndex(BookIndexKeys(LongArray(0)), ShortArray(0), events, kinds, custom)
                val history = ArrayDeque<String>()
                fun count(key: Long) { counts.computeIfPresent(key) { _, n -> minOf(2, n + 1) } }
                for (paragraph in paragraphs) {
                    val words = ReplyIndex.words(paragraph)
                    val full = history.toList() + words
                    for (end in history.size until full.size) {
                        count(key(full, end))
                        val prefixSize = end - history.size + 1
                        if (history.isNotEmpty() && prefixSize < WINDOW) count(shortKey(words.subList(0, prefixSize)))
                    }
                    remember(history, words)
                }
                val entries = HashMap<Long, Pair<Int, Int>>()
                for (mark in pending) {
                    val at = mark.candidates.firstOrNull { counts[it.key] == 1 && it.key !in entries } ?: continue
                    entries[at.key] = mark.event to at.offset
                }
                val sorted = entries.entries.sortedBy { it.key }
                return EventIndex(BookIndexKeys(LongArray(sorted.size) { sorted[it].key }),
                    ShortArray(sorted.size) { sorted[it].value.first.toShort() }, events, kinds, custom,
                    offsets = ByteArray(sorted.size) { sorted[it].value.second.toByte() })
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
            val offsets = o.optString("offsets").takeIf { it.isNotEmpty() }?.let {
                java.util.Base64.getDecoder().decode(it).also { shifts ->
                    require(shifts.size == n && shifts.all { shift -> shift in -6..0 }) { "Некорректные позиции событий" }
                }
            }
            return EventIndex(BookIndexKeys(keys), values, events, kinds, custom, verified, offsets)
        }

        val EMPTY = EventIndex(BookIndexKeys(LongArray(0)), ShortArray(0), emptyList())
    }
}
